package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.domain.*;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestReview.Intervention;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryReviewPolicy.Snapshot;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewRequests;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewRequestStore;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;

/** Permanent reservation, one-shot send permit, then an authorized bounded send.
 * Never delete reservations/redrive unknown effects: an absent comment search cannot prove absence.
 */
public final class JdbcReviewRequestStore implements ReviewRequestStore, DeepReviewRequests {
    private static final Duration DEEP_DEADLINE = Duration.ofSeconds(45);
    private static final Duration DEEP_COMMIT_MARGIN = Duration.ofSeconds(2);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate deepTransactions;
    private final JdbcReviewStateStore states;
    private final JdbcRepositoryPolicy repositoryPolicy;
    private final JdbcSandboxCodexBudget sandboxBudget;

    public JdbcReviewRequestStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this(jdbc, manager, new JdbcReviewStateStore(jdbc, manager));
    }

    public JdbcReviewRequestStore(JdbcTemplate jdbc, PlatformTransactionManager manager, JdbcReviewStateStore states) {
        this(jdbc, manager, states, null);
    }

    public JdbcReviewRequestStore(JdbcTemplate jdbc, PlatformTransactionManager manager, JdbcReviewStateStore states,
            JdbcSandboxCodexBudget sandboxBudget) {
        this.jdbc = jdbc;
        this.states = states;
        this.repositoryPolicy = new JdbcRepositoryPolicy(jdbc);
        this.sandboxBudget = sandboxBudget;
        PostgresDeadlines.requireTransactionTimeout(jdbc, "review requests");
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setTimeout(8);
        deepTransactions = new TransactionTemplate(manager);
        deepTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        deepTransactions.setTimeout(Math.toIntExact(DEEP_DEADLINE.toSeconds()));
    }
    private <T> T transaction(Supplier<T> operation) {
        try {
            return transactions.execute(status -> {
                try {
                    PostgresDeadlines.apply(jdbc, Duration.ofSeconds(8));
                    return operation.get();
                } catch (RuntimeException failure) { throw ReviewRequestFailure.sanitized(failure); }
            });
        } catch (RuntimeException failure) { throw ReviewRequestFailure.sanitized(failure); }
    }
    @Override public Reservation reserve(ReviewRequest request, long actorId, int limit, Runnable authorize, Runnable approve) {
        if (request.trigger() == ReviewRequest.Trigger.APPROVED_DEEP_REVIEW) {
            throw new ReviewRequestFailure(UNSUPPORTED_TRIGGER);
        }
        return reserveRequest(request, actorId, limit, authorize, ignored -> {}, () -> {}, approve);
    }

    private Reservation reserveRequest(ReviewRequest request, long actorId, int limit, Runnable authorize,
            Consumer<PullRequestReview> validateCurrent, Runnable requireCurrentBeforePause, Runnable approve) {
        requireIndependentDispatch();
        if (actorId <= 0 || limit < 1 || limit > 6) throw new IllegalArgumentException("Invalid review policy");
        var reservation = transaction(() -> {
            var pr = request.pr();
            authorize.run();
            PostgresLocks.lockPr(jdbc, pr);
            if (request.sourceDeliveryId() != null) requireSourceDelivery(request);
            var existing = jdbc.query("""
                    SELECT id, state, actor_id, request_trigger FROM review_requests WHERE request_key = ?
                    """, (rs, row) -> {
                if (request.trigger() == ReviewRequest.Trigger.APPROVED_DEEP_REVIEW
                        && (rs.getLong("actor_id") != actorId
                            || !request.trigger().name().equals(rs.getString("request_trigger")))) {
                    throw new ReviewRequestFailure(ACTOR_DENIED);
                }
                return new Reservation(rs.getObject("id", UUID.class), State.valueOf(rs.getString("state")), false);
            }, request.key());
            // The caller authorizes duplicate reads; only a new reservation needs policy/budget approval.
            if (!existing.isEmpty()) {
                var found = existing.getFirst();
                if (request.trigger() == ReviewRequest.Trigger.APPROVED_DEEP_REVIEW && found.state() == State.RESERVED
                        && !hasMeteredDeepAttempt(request, found.id())) {
                    // A budget denial leaves an unused reservation. An admitted attempt is handled by metering.
                    validateCurrent.accept(requireCurrentVisit(request));
                }
                // A planned retry reconciles START_REVIEW from a receipt committed by an earlier attempt.
                if (request.plannedCommandId() != null && (found.state() == State.COMMENT_CREATED
                        || found.state() == State.COMMENT_CREATED_HEAD_UNCONFIRMED)) {
                    startPlannedReview(request);
                }
                return found;
            }
            var current = requireCurrentVisit(request);
            validateCurrent.accept(current);
            // A V13 match preserves deduplication. Only the epoch in the original key authorizes a send.
            var reconciled = jdbc.query("""
                    SELECT id, state FROM review_requests
                    WHERE installation_id = ? AND repository_id = ? AND pr_number = ? AND head_sha = ?
                        AND stage = ? AND provider = ? AND reconciled_head_epoch = ?
                    """, (rs, row) -> new Reservation(rs.getObject("id", UUID.class),
                    State.valueOf(rs.getString("state")), false), request.pr().scope().installationId(),
                    request.pr().scope().repositoryId(), request.pr().number(), request.headSha(),
                    request.stage(), request.provider(), request.headEpoch());
            if (!reconciled.isEmpty()) {
                if (request.trigger() == ReviewRequest.Trigger.APPROVED_DEEP_REVIEW) {
                    throw new ReviewRequestFailure(POLICY_DENIED);
                }
                return reconciled.getFirst();
            }
            var active = repositoryPolicy.lockCurrent(pr.scope());
            var pinned = request.plannedCommandId() == null ? active
                    : repositoryPolicy.pinned(pr.scope(), requirePlannedReview(request, current));
            requireRepositoryPolicy(request, current, pinned, active);
            if (request.plannedCommandId() == null && alreadyQueued(request)) {
                throw new ReviewRequestFailure(POLICY_DENIED);
            }
            long used = usedIterations(jdbc, pr);
            long occupied = repositoryPolicy.occupied(pr, request.plannedCommandId());
            if (occupied >= Math.min(limit, pinned.effectiveIterationCap(active))) {
                // An untracked PR has no aggregate to pause; never create one from an unverified request head.
                if (current == null) throw new ReviewRequestFailure(LIMIT_REACHED);
                // Only consumed deployment slots stop the PR; tentative outbox slots or a lowered policy cap just deny.
                if (used < limit) throw new ReviewRequestFailure(LIMIT_REACHED);
                requireCurrentBeforePause.run();
                states.stopLocked(current, Intervention.ITERATION_LIMIT);
                return null; // Commit the pause before exposing the denial.
            }
            requireEligible(request, current, used + 1);
            approve.run();
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO review_requests (id, request_key, installation_id, repository_id, pr_number,
                        head_sha, stage, provider, actor_id, head_epoch, iteration, planned_command_id,
                        repository_policy_version, request_trigger, source_delivery_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, request.key(), request.pr().scope().installationId(), request.pr().scope().repositoryId(),
                    request.pr().number(), request.headSha(), request.stage(), request.provider(), actorId,
                    request.headEpoch(), used + 1, request.plannedCommandId(), pinned.version(), request.trigger().name(),
                    request.sourceDeliveryId());
            if (sandboxBudget != null) sandboxBudget.reserve(request);
            return new Reservation(id, State.RESERVED, true);
        });
        if (reservation == null) throw new ReviewRequestFailure(LIMIT_REACHED);
        return reservation;
    }

    private void requireSourceDelivery(ReviewRequest request) {
        String action = switch (request.trigger()) {
            case PR_OPENED -> "opened";
            case PR_READY -> "ready_for_review";
            case PR_SYNCHRONIZE -> "synchronize";
            case PR_REOPENED -> "reopened";
            default -> throw new ReviewRequestFailure(UNSUPPORTED_TRIGGER);
        };
        var pr = request.pr();
        boolean matched = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM inbox_events
                    WHERE id = ? AND event_type = 'pull_request' AND event_action = ?
                        AND delivery_id ~* '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                        AND (installation_id, repository_id, pr_number, head_sha) = (?, ?, ?, ?))
                """, Boolean.class, request.sourceDeliveryId(), action, pr.scope().installationId(),
                pr.scope().repositoryId(), pr.number(), request.headSha()));
        if (!matched) throw new ReviewRequestFailure(UNSUPPORTED_TRIGGER);
    }
    @Override public void send(ReviewRequest request, UUID id, Runnable guards, Function<Runnable, Receipt> effect) {
        if (request.trigger() == ReviewRequest.Trigger.APPROVED_DEEP_REVIEW) {
            throw new ReviewRequestFailure(UNSUPPORTED_TRIGGER);
        }
        requireIndependentDispatch();
        try {
            transaction(() -> {
                PostgresLocks.lockPr(jdbc, request.pr());
                guards.run();
                int claimed = jdbc.update("""
                        UPDATE review_requests SET state = 'ATTEMPTED'
                        WHERE id = ? AND request_key = ? AND state = 'RESERVED'
                            AND request_trigger IS DISTINCT FROM 'APPROVED_DEEP_REVIEW'
                        """,
                        id, request.key());
                if (claimed != 1) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                // Policy is enforced once, under the lock held across the effect; a denial there is still NOT_SENT.
                return null;
            });
        } catch (RuntimeException failure) {
            // Another holder may own a non-RESERVED row; only our own still-RESERVED row is provably unsent.
            // A transient planned failure leaves the rolled-back row RESERVED for the fenced worker to resume.
            if (!(failure instanceof ReviewRequestFailure known && known.code() == OUTCOME_UNKNOWN)
                    && !resumable(request, failure)) {
                markNotSent(request, id, State.RESERVED);
            }
            throw failure;
        }
        var effectReturned = new AtomicBoolean();
        try {
            transaction(() -> {
                PostgresLocks.lockPr(jdbc, request.pr());
                guards.run(); // Holds live installation membership locks throughout the external effect.
                var requestStates = jdbc.query("SELECT state FROM review_requests WHERE id = ? AND request_key = ? FOR UPDATE",
                        (rs, row) -> State.valueOf(rs.getString(1)), id, request.key());
                if (requestStates.size() != 1 || requestStates.getFirst() != State.ATTEMPTED) {
                    throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                }
                Runnable policyCheck = sendPolicyCheck(request, id);
                policyCheck.run();
                if (sandboxBudget != null) sandboxBudget.requireHeld(request);
                Receipt receipt = effect.apply(() -> {
                    guards.run();
                    policyCheck.run();
                });
                effectReturned.set(true);
                if (receipt == null || receipt.commentId() <= 0) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                jdbc.update("UPDATE review_requests SET state = ?, comment_id = ?, completed_at = clock_timestamp() WHERE id = ?",
                        (receipt.headConfirmed() ? State.COMMENT_CREATED : State.COMMENT_CREATED_HEAD_UNCONFIRMED).name(),
                        receipt.commentId(), id);
                return null;
            });
        } catch (RuntimeException failure) {
            // After the effect returned, a statement or COMMIT failure may hide a created comment.
            if (effectReturned.get() || failure instanceof ReviewRequestFailure known && known.code() == OUTCOME_UNKNOWN) {
                throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            }
            // The effect never returned, so a transient planned failure provably posted nothing.
            if (resumable(request, failure)) {
                restoreReserved(request, id);
            } else {
                markNotSent(request, id, State.ATTEMPTED);
            }
            throw failure;
        }
        if (request.plannedCommandId() == null) return;
        // The receipt is committed first; a failure here is reconciled by the retry's reserve().
        try {
            transaction(() -> {
                PostgresLocks.lockPr(jdbc, request.pr());
                guards.run();
                startPlannedReview(request);
                return null;
            });
        } catch (RuntimeException failure) {
            throw new ReviewRequestFailure(STORE_UNAVAILABLE);
        }
    }

    @Override
    public Optional<UUID> findMeteredDeepReview(DeepReview.Input input, Runnable authorize) {
        requireIndependentDispatch();
        var request = deepRequest(input);
        return transaction(() -> {
            authorize.run();
            return jdbc.query("""
                    SELECT r.id, r.actor_id, r.request_trigger, r.deep_guidance ->> 'baseSha' AS base_sha
                    FROM review_requests r
                    JOIN provider_usage_attempts u ON u.invocation_id = r.id AND u.ordinal = 1
                        AND (u.installation_id, u.repository_id, u.pr_number, u.head_sha, u.provider)
                          = (r.installation_id, r.repository_id, r.pr_number, r.head_sha, r.provider)
                    WHERE r.request_key = ?
                    """, (rs, row) -> {
                if (rs.getLong("actor_id") != input.actorId()
                        || !request.trigger().name().equals(rs.getString("request_trigger"))) {
                    throw new ReviewRequestFailure(ACTOR_DENIED);
                }
                String base = rs.getString("base_sha");
                if (base != null && !base.equals(input.baseSha())) throw new ReviewRequestFailure(POLICY_DENIED);
                return rs.getObject("id", UUID.class);
            }, request.key()).stream().findFirst();
        });
    }

    @Override
    public UUID reserveDeepReview(DeepReview.Input input, Runnable authorize, Runnable requireCurrentBeforePause) {
        var request = deepRequest(input);
        return reserveRequest(request, input.actorId(), RepositoryReviewPolicy.MAX_ITERATIONS, authorize,
                current -> requireDeepBaseline(input, current), requireCurrentBeforePause, () -> {}).id();
    }

    private boolean hasMeteredDeepAttempt(ReviewRequest request, UUID id) {
        var pr = request.pr();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM provider_usage_attempts
                    WHERE invocation_id = ? AND ordinal = 1
                      AND (installation_id, repository_id, pr_number, head_sha, provider) = (?, ?, ?, ?, ?))
                """, Boolean.class, id, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                request.headSha(), request.provider()));
    }

    /**
     * The caller already holds the independently committed provider-budget permit. Keep policy,
     * PR and membership locks until the bounded observation returns. Provider usage owns settlement.
     */
    @Override
    public void sendDeepReview(DeepReview.Input input, UUID id, ReviewGuidance.Provenance guidance,
            Runnable authorize, Duration effectWindow, Consumer<Runnable> effect) {
        requireIndependentDispatch();
        if (!input.baseSha().equals(guidance.baseSha())) throw new ReviewRequestFailure(POLICY_DENIED);
        var request = deepRequest(input);
        var pr = request.pr();
        // Durably consume the permit before the effect, so a later rollback cannot hide a POST.
        transaction(() -> {
            authorize.run();
            PostgresLocks.lockPr(jdbc, pr);
            requireDeepBaseline(input, requireCurrentVisit(request));
            int claimed = jdbc.update("""
                    UPDATE review_requests SET state = 'ATTEMPTED', deep_guidance = CAST(? AS jsonb)
                    WHERE id = ? AND request_key = ? AND request_trigger = 'APPROVED_DEEP_REVIEW'
                      AND actor_id = ? AND state = 'RESERVED'
                    """, JSON.writeValueAsString(guidance), id, request.key(), input.actorId());
            if (claimed != 1) throw new ReviewRequestFailure(POLICY_DENIED);
            return null;
        });
        long deadline = System.nanoTime() + DEEP_DEADLINE.toNanos();
        long requiredNanos = effectWindow.plus(DEEP_COMMIT_MARGIN).toNanos();
        var guarded = new AtomicBoolean();
        try {
            deepTransactions.executeWithoutResult(status -> {
                try {
                    // The HTTP exchange is idle from PostgreSQL's perspective. Keep the overall transaction deadline.
                    jdbc.execute("SET LOCAL idle_in_transaction_session_timeout = 0");
                    PostgresDeadlines.apply(jdbc, DEEP_DEADLINE);
                    authorize.run();
                    PostgresLocks.lockPr(jdbc, pr);
                    requireDeepBaseline(input, requireCurrentVisit(request));
                    var requestStates = jdbc.query("SELECT state FROM review_requests WHERE id = ? AND request_key = ? FOR UPDATE",
                            (rs, row) -> State.valueOf(rs.getString(1)), id, request.key());
                    if (requestStates.size() != 1 || requestStates.getFirst() != State.ATTEMPTED) {
                        throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                    }
                    Runnable policy = sendPolicyCheck(request, id);
                    policy.run();
                    effect.accept(() -> {
                        policy.run();
                        if (deadline - System.nanoTime() < requiredNanos) {
                            throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
                        }
                        guarded.set(true); // The caller sends immediately after this guard returns.
                    });
                } catch (RuntimeException failure) {
                    throw ReviewRequestFailure.sanitized(failure);
                }
            });
        } catch (RuntimeException failure) {
            var sanitized = ReviewRequestFailure.sanitized(failure);
            // Only a failure before the final guard passed is provably unsent.
            if (!guarded.get() && !(sanitized instanceof ReviewRequestFailure known && known.code() == OUTCOME_UNKNOWN)) {
                markDeepNotSent(request, id);
            }
            throw sanitized;
        }
    }

    /** Reuse the same baseline, provenance and policy fence for publication of a completed result. */
    Runnable publicationGuard(DeepReview.Input input, DeepReview.Result result) {
        var request = deepRequest(input);
        if (!request.provider().equals(result.provider())) throw new ReviewRequestFailure(POLICY_DENIED);
        requireDeepBaseline(input, requireCurrentVisit(request));
        boolean completed = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM review_requests r
                    JOIN provider_usage_attempts u ON u.invocation_id = r.id AND u.ordinal = 1
                    WHERE r.id = ? AND r.request_key = ? AND r.actor_id = ?
                      AND r.request_trigger = 'APPROVED_DEEP_REVIEW' AND r.state = 'ATTEMPTED'
                      AND (u.installation_id, u.repository_id, u.pr_number, u.head_sha, u.provider)
                          = (r.installation_id, r.repository_id, r.pr_number, r.head_sha, r.provider)
                      AND u.model = ? AND u.outcome = 'SUCCEEDED'
                )
                """, Boolean.class, result.requestId(), request.key(), input.actorId(), result.model()));
        if (!completed) throw new ReviewRequestFailure(POLICY_DENIED);
        return sendPolicyCheck(request, result.requestId());
    }

    /** Best effort: if this fails the row keeps its conservative ATTEMPTED state. */
    private void markDeepNotSent(ReviewRequest request, UUID id) {
        try {
            transaction(() -> jdbc.update("""
                    UPDATE review_requests SET state = 'NOT_SENT', completed_at = clock_timestamp()
                    WHERE id = ? AND request_key = ? AND state = 'ATTEMPTED'
                        AND request_trigger = 'APPROVED_DEEP_REVIEW'
                    """, id, request.key()));
        } catch (RuntimeException ignored) {
            // Keep the original actionable failure.
        }
    }

    private ReviewRequest deepRequest(DeepReview.Input input) {
        return new ReviewRequest(input.pr(), input.headSha(), "DEEP", "openai",
                ReviewRequest.Trigger.APPROVED_DEEP_REVIEW, input.actorId(), false, input.headEpoch());
    }

    private void requireDeepBaseline(DeepReview.Input input, PullRequestReview current) {
        if (current == null || current.version() != input.expectedVersion()
                || current.state() != PullRequestReview.State.DEEP_REVIEW
                || !input.headSha().equals(current.baselineCleanSha()) || current.deepCleanSha() != null
                || JdbcGeneralFeedbackStore.blocking(jdbc, input.pr(), input.headSha())) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        var pr = input.pr();
        boolean proven = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM (
                        SELECT transition_id, action FROM pr_review_transitions
                        WHERE (installation_id, repository_id, pr_number) = (?, ?, ?)
                          AND action IN ('BASELINE_CLEAN', 'UPDATE_HEAD', 'CONFIRM_HEAD')
                        ORDER BY resulting_version DESC LIMIT 1
                    ) latest JOIN review_clean_evidence e
                      ON (e.installation_id, e.repository_id, e.pr_number, e.transition_id) = (?, ?, ?, latest.transition_id)
                    WHERE latest.action = 'BASELINE_CLEAN' AND e.stage = 'BASELINE'
                        AND e.head_sha = ? AND e.reviewed_base_sha = ?
                )
                """, Boolean.class, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                pr.scope().installationId(), pr.scope().repositoryId(), pr.number(), input.headSha(), input.baseSha()));
        if (!proven) throw new ReviewRequestFailure(POLICY_DENIED);
    }

    /** Only the fenced planned worker resumes a permit; standard callers keep the NOT_SENT tombstone. */
    private static boolean resumable(ReviewRequest request, RuntimeException failure) {
        if (request.plannedCommandId() == null) return false;
        if (failure instanceof AuthorizationUnavailable) return true;
        return failure instanceof ReviewRequestFailure known && switch (known.code()) {
            case REMOTE_UNAVAILABLE, STORE_UNAVAILABLE, PR_NOT_READY, CI_NOT_PASSED, CAPABILITY_UNVERIFIED,
                    QUIET_HOURS -> true;
            default -> false;
        };
    }

    private void startPlannedReview(ReviewRequest request) {
        states.load(request.pr(), false)
                .ifPresent(current -> states.reconcilePlannedStartLocked(current, request.plannedCommandId()));
    }

    /** Best effort: if this fails the row stays ATTEMPTED and a retry reports OUTCOME_UNKNOWN. */
    private void restoreReserved(ReviewRequest request, UUID id) {
        try {
            transaction(() -> jdbc.update("""
                    UPDATE review_requests SET state = 'RESERVED'
                    WHERE id = ? AND request_key = ? AND state = 'ATTEMPTED'
                    """, id, request.key()));
        } catch (RuntimeException ignored) {
            // Keep the original failure; an ATTEMPTED row is never reused as a permit.
        }
    }

    static long usedIterations(JdbcTemplate jdbc, PullRequestId pr) {
        return jdbc.queryForObject("""
                SELECT coalesce(max(iteration), 0) FROM review_requests
                WHERE installation_id = ? AND repository_id = ? AND pr_number = ?
                """, Long.class, pr.scope().installationId(), pr.scope().repositoryId(), pr.number());
    }

    /** The latest START_REVIEW transition identifies the planned request that owns the active baseline. */
    static Optional<UUID> plannedBaseline(JdbcTemplate jdbc, PullRequestId pr, String headSha) {
        return jdbc.query("""
                SELECT r.id FROM (
                    SELECT transition_id FROM pr_review_transitions
                    WHERE (installation_id, repository_id, pr_number) = (?, ?, ?) AND action = 'START_REVIEW'
                    ORDER BY resulting_version DESC LIMIT 1
                ) started JOIN review_requests r ON r.id = started.transition_id
                WHERE r.planned_command_id IS NOT NULL
                    AND (r.installation_id, r.repository_id, r.pr_number, r.head_sha) = (?, ?, ?, ?)
                """, (rs, row) -> rs.getObject(1, UUID.class), pr.scope().installationId(), pr.scope().repositoryId(),
                pr.number(), pr.scope().installationId(), pr.scope().repositoryId(), pr.number(), headSha)
                .stream().findFirst();
    }

    private PullRequestReview requireCurrentVisit(ReviewRequest request) {
        var pr = request.pr();
        // Standalone callers can still use epoch 0 before the lifecycle tracks the PR.
        var current = states.load(pr, false).orElse(null);
        if (current != null && !current.headSha().equals(request.headSha())
                || request.headEpoch() != JdbcFixCorrelationStore.headEpoch(jdbc, pr, request.headSha())) {
            throw new ReviewRequestFailure(STALE_HEAD);
        }
        return current;
    }

    private Runnable sendPolicyCheck(ReviewRequest request, UUID id) {
        var current = requireCurrentVisit(request);
        var reservation = jdbc.queryForMap("SELECT iteration, repository_policy_version FROM review_requests WHERE id = ?", id);
        long iteration = (Long) reservation.get("iteration");
        var scope = request.pr().scope();
        var active = repositoryPolicy.lockCurrent(scope);
        Long version = (Long) reservation.get("repository_policy_version");
        var pinned = repositoryPolicy.pinned(scope, version);
        requireEligible(request, current, iteration);
        if (request.plannedCommandId() != null && !Objects.equals(version, requirePlannedReview(request, current))) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        if (repositoryPolicy.occupied(request.pr(), null) > pinned.effectiveIterationCap(active)) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        return () -> requireRepositoryPolicy(request, current, pinned, active);
    }

    private void requireRepositoryPolicy(ReviewRequest request, PullRequestReview current, Snapshot pinned, Snapshot active) {
        // The live hold governs; work admitted during a pause runs under its pinned rules after resume.
        if (active.held()) throw new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
        if (!pinned.policy().allows(request.stage(), request.provider())
                || !active.policy().allows(request.stage(), request.provider())) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        if ((pinned.policy().requirePassingCi() || active.policy().requirePassingCi())
                && (current == null || current.ci() != ReviewTransition.Ci.PASSED)) {
            throw new ReviewRequestFailure(CI_NOT_PASSED);
        }
        var now = repositoryPolicy.now();
        if (pinned.quiet(now) || active.quiet(now)) throw new ReviewRequestFailure(QUIET_HOURS);
    }

    private boolean alreadyQueued(ReviewRequest request) {
        var pr = request.pr();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_commands o JOIN review_cycles c ON c.id = o.review_cycle_id
                    WHERE o.command_type = 'REQUEST_REVIEW' AND o.status <> 'CANCELLED'
                        AND (o.planned_head_epoch IS NULL OR o.planned_head_epoch = ?)
                        AND (o.installation_id, o.repository_id, c.pr_number, o.expected_head_sha,
                            c.stage, o.target_provider) = (?, ?, ?, ?, ?, ?))
                """, Boolean.class, request.headEpoch(), pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                request.headSha(), request.stage(), request.provider()));
    }

    private void requireIndependentDispatch() {
        if (JdbcWorkQueue.GENERIC_DISPATCH.isBound()) {
            // The generic worker may hold the PR lock on another connection until its gateway returns.
            throw new DurableWork.Failure(DurableWork.ErrorCode.UNSUPPORTED_COMMAND, false);
        }
    }

    private void requireEligible(ReviewRequest request, PullRequestReview current, long iteration) {
        if (current != null && current.state() == PullRequestReview.State.PAUSED) {
            throw new ReviewRequestFailure(current.intervention() == null ? POLICY_DENIED : HUMAN_INTERVENTION_REQUIRED);
        }
        if (request.plannedCommandId() != null) {
            return;
        }
        if (current != null && current.ci() == ReviewTransition.Ci.PASSED) return;
        var pr = request.pr();
        boolean reReview = request.headEpoch() != 0 || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM review_requests
                    WHERE installation_id = ? AND repository_id = ? AND pr_number = ? AND stage = ? AND iteration < ?)
                OR EXISTS (SELECT 1 FROM pr_review_transitions
                    WHERE installation_id = ? AND repository_id = ? AND pr_number = ?
                    AND action IN ('BLOCKING_FINDINGS', 'AWAIT_FIX'))
                """, Boolean.class, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(), request.stage(),
                iteration, pr.scope().installationId(), pr.scope().repositoryId(), pr.number()));
        if (reReview) throw new ReviewRequestFailure(CI_NOT_PASSED);
    }

    private Long requirePlannedReview(ReviewRequest request, PullRequestReview current) {
        if (current == null || current.state() != PullRequestReview.State.WAITING_FOR_REVIEW) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        if (current.ci() != ReviewTransition.Ci.PASSED) throw new ReviewRequestFailure(CI_NOT_PASSED);
        var pr = request.pr();
        var findings = JdbcGeneralFeedbackStore.findingGates(jdbc, pr, request.headSha());
        if (findings.generalNeedsDisposition() || !findings.inlinePending() && !findings.generalPending()) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        var versions = jdbc.query("""
                SELECT o.repository_policy_version FROM outbox_commands o JOIN review_cycles c ON c.id = o.review_cycle_id
                    WHERE o.id = ? AND o.status = 'PROCESSING' AND o.command_type = 'REQUEST_REVIEW'
                        AND o.planned_head_epoch = ? AND (o.installation_id, o.repository_id, c.pr_number,
                            o.expected_head_sha, c.stage, o.target_provider) = (?, ?, ?, ?, ?, ?)
                """, (rs, row) -> rs.getObject(1, Long.class), request.plannedCommandId(), request.headEpoch(),
                pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                request.headSha(), request.stage(), request.provider());
        if (versions.isEmpty()) throw new ReviewRequestFailure(POLICY_DENIED);
        return versions.getFirst();
    }

    /** Best effort: if this fails the row keeps its conservative RESERVED/ATTEMPTED state. */
    private void markNotSent(ReviewRequest request, UUID id, State expected) {
        try {
            transaction(() -> jdbc.update("""
                    UPDATE review_requests SET state = 'NOT_SENT', completed_at = clock_timestamp()
                    WHERE id = ? AND request_key = ? AND state = ?
                        AND request_trigger IS DISTINCT FROM 'APPROVED_DEEP_REVIEW'
                    """, id, request.key(), expected.name()));
        } catch (RuntimeException ignored) {
            // Keep the original actionable failure; never weaken the tombstone.
        }
    }
}
