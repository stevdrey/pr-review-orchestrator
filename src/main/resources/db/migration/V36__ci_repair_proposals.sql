ALTER TABLE pr_review_transitions ADD COLUMN failed_workflow_ids bigint[],
    ADD COLUMN passed_workflow_ids bigint[],
    ADD CHECK (passed_workflow_ids IS NULL OR action = 'RECONCILE_CI'),
    ADD CHECK (failed_workflow_ids IS NULL OR (action = 'RECONCILE_CI' AND ci_status = 'FAILED'));

-- Journal inserts from the scoped repair function have a restricted search path.
CREATE OR REPLACE FUNCTION enqueue_pr_domain_event() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    new_event_id uuid := gen_random_uuid();
BEGIN
    INSERT INTO "${flyway:defaultSchema}".pr_domain_events (id, installation_id, repository_id, pr_number, transition_id)
    VALUES (new_event_id, NEW.installation_id, NEW.repository_id, NEW.pr_number, NEW.transition_id);

    INSERT INTO "${flyway:defaultSchema}".pr_event_deliveries (subscription_id, event_id)
    SELECT id, new_event_id FROM "${flyway:defaultSchema}".pr_event_subscriptions
    WHERE installation_id = NEW.installation_id AND repository_id = NEW.repository_id
        AND (pr_number IS NULL OR pr_number = NEW.pr_number) AND revoked_at IS NULL;
    RETURN NEW;
END;
$$;

ALTER TABLE fix_worker_attempts DROP CONSTRAINT fix_worker_attempts_status_check;
ALTER TABLE fix_worker_attempts
    ADD COLUMN repair_observation_id uuid,
    ADD COLUMN repair_workflow_id bigint CHECK (repair_workflow_id > 0),
    ADD COLUMN repair_fingerprint text CHECK (repair_fingerprint ~ '^[0-9a-f]{64}$'),
    ADD COLUMN repair_verifier_image_id text CHECK (repair_verifier_image_id ~ '^sha256:[0-9a-f]{64}$'
        AND repair_verifier_image_id <> image_id),
    ADD COLUMN repair_scope_sha256 text CHECK (repair_scope_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CHECK (num_nonnulls(repair_observation_id, repair_workflow_id, repair_fingerprint,
        repair_verifier_image_id, repair_scope_sha256) IN (0, 5)),
    ADD CONSTRAINT fix_worker_attempts_status_check CHECK (status IN (
        'RUNNING', 'DISABLED', 'NO_PATCH', 'PROPOSED', 'STALE', 'TIMED_OUT',
        'OUTPUT_LIMIT', 'WORKER_FAILED', 'CLEANUP_REQUIRED', 'RECOVERED')
        OR (repair_observation_id IS NOT NULL
            AND status IN ('CI_NO_PROGRESS', 'NOT_REPRODUCED', 'TEST_FAILED', 'OUT_OF_SCOPE'))),
    ADD FOREIGN KEY (installation_id, repository_id, pr_number, repair_observation_id)
        REFERENCES pr_review_transitions (installation_id, repository_id, pr_number, transition_id);

-- The latest observation must belong to this head visit. Admission requires the exact approved observation.
-- Settlement accepts a newer failure in the same head visit only if the approved workflow never passed.
CREATE FUNCTION fix_worker_ci_observation_current(
    p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_observation uuid, p_workflow bigint,
    p_allow_newer boolean
) RETURNS boolean LANGUAGE sql SET search_path = pg_catalog, pg_temp AS $$
    SELECT coalesce((
        SELECT latest.resulting_head_sha = p_head AND latest.ci_status = 'FAILED'
            AND p_workflow = ANY(latest.failed_workflow_ids)
            AND (latest.transition_id = p_observation OR (p_allow_newer AND NOT EXISTS (
                SELECT 1 FROM "${flyway:defaultSchema}".pr_review_transitions visit
                WHERE (visit.installation_id, visit.repository_id, visit.pr_number) = (p_installation, p_repository, p_pr)
                    AND (visit.action IN ('UPDATE_HEAD', 'CONFIRM_HEAD') OR visit.ci_status = 'PASSED'
                        OR p_workflow = ANY(visit.passed_workflow_ids))
                    AND visit.resulting_version > (
                        SELECT approved.resulting_version FROM "${flyway:defaultSchema}".pr_review_transitions approved
                        WHERE (approved.installation_id, approved.repository_id, approved.pr_number,
                            approved.transition_id) = (p_installation, p_repository, p_pr, p_observation))
            )))
        FROM "${flyway:defaultSchema}".pr_review_transitions latest
        WHERE (latest.installation_id, latest.repository_id, latest.pr_number) = (p_installation, p_repository, p_pr)
            AND latest.action IN ('RECONCILE_CI', 'UPDATE_HEAD', 'CONFIRM_HEAD')
        ORDER BY latest.resulting_version DESC LIMIT 1
    ), false);
$$;
REVOKE ALL ON FUNCTION fix_worker_ci_observation_current(bigint, bigint, integer, text, uuid, bigint, boolean) FROM PUBLIC;

CREATE FUNCTION reserve_ci_repair(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_archive text, p_image text, p_observation uuid, p_workflow bigint, p_fingerprint text, p_verifier text, p_scope text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    repeated boolean;
    outcome text;
BEGIN
    IF p_observation IS NULL OR p_workflow IS NULL OR p_fingerprint IS NULL OR p_verifier IS NULL OR p_scope IS NULL
        OR NOT "${flyway:defaultSchema}".fix_worker_operator_allowed(p_installation, p_repository, p_operator) THEN
        RETURN 'REJECTED';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('review-pr:' || p_installation || ':' || p_repository || ':' || p_pr, 0));
    IF NOT "${flyway:defaultSchema}".fix_worker_target_current(p_installation, p_repository, p_pr, p_head, p_operator)
        OR NOT "${flyway:defaultSchema}".fix_worker_ci_observation_current(
            p_installation, p_repository, p_pr, p_head, p_observation, p_workflow, false) THEN
        RETURN 'REJECTED';
    END IF;

    -- Compare only with attempts that produced a candidate. Infrastructure failures, unreproduced failures
    -- and earlier pauses tried no repair. A later pass of this workflow or a human resume starts afresh.
    SELECT a.repair_fingerprint = p_fingerprint
        AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".pr_review_transitions reset
            WHERE (reset.installation_id, reset.repository_id, reset.pr_number) = (p_installation, p_repository, p_pr)
                AND (reset.ci_status = 'PASSED' OR p_workflow = ANY(reset.passed_workflow_ids)
                    OR reset.action = 'RESUME')
                AND reset.resulting_version > previous.resulting_version
        ) FROM "${flyway:defaultSchema}".fix_worker_attempts a
    JOIN "${flyway:defaultSchema}".pr_review_transitions previous
        ON (previous.installation_id, previous.repository_id, previous.pr_number, previous.transition_id)
            = (a.installation_id, a.repository_id, a.pr_number, a.repair_observation_id)
    WHERE (a.installation_id, a.repository_id, a.pr_number) = (p_installation, p_repository, p_pr)
        AND a.repair_workflow_id = p_workflow
        AND a.head_sha <> p_head AND a.status IN ('PROPOSED', 'STALE', 'TEST_FAILED', 'OUT_OF_SCOPE')
    ORDER BY previous.resulting_version DESC LIMIT 1 INTO repeated;

    IF repeated THEN
        -- A manual reservation shares this row lock. Upgrade before taking the unique attempt key it may wait on.
        PERFORM 1 FROM "${flyway:defaultSchema}".pr_review_states
        WHERE (installation_id, repository_id, pr_number) = (p_installation, p_repository, p_pr) FOR UPDATE;
    END IF;
    outcome := CASE WHEN repeated THEN 'CI_NO_PROGRESS' ELSE 'RUNNING' END;
    INSERT INTO "${flyway:defaultSchema}".fix_worker_attempts (
        attempt_id, installation_id, repository_id, pr_number, head_sha, operator_id, operator_role,
        archive_sha256, image_id, repair_observation_id, repair_workflow_id, repair_fingerprint,
        repair_verifier_image_id, repair_scope_sha256, status, finished_at
    ) VALUES (p_attempt, p_installation, p_repository, p_pr, p_head, p_operator, session_user,
        p_archive, p_image, p_observation, p_workflow, p_fingerprint, p_verifier, p_scope, outcome,
        CASE WHEN repeated THEN clock_timestamp() END)
    ON CONFLICT DO NOTHING;
    IF NOT FOUND THEN RETURN 'REJECTED'; END IF;
    IF NOT coalesce(repeated, false) THEN RETURN 'RESERVED'; END IF;

    -- The advisory lock matches the Java lifecycle. Record the same transition and outbox event
    -- as its no-progress guard, in the transaction that consumes this repair key.
    WITH paused AS (
        UPDATE "${flyway:defaultSchema}".pr_review_states
            SET state = 'PAUSED', resume_state = state, intervention = 'NO_PROGRESS', version = version + 1
            WHERE (installation_id, repository_id, pr_number) = (p_installation, p_repository, p_pr)
            RETURNING version
    )
    INSERT INTO "${flyway:defaultSchema}".pr_review_transitions (
        installation_id, repository_id, pr_number, transition_id, expected_version, expected_head_sha,
        action, resulting_version, resulting_head_sha, resulting_state
    )
    SELECT p_installation, p_repository, p_pr, p_attempt, version - 1, p_head,
        'STOP_NO_PROGRESS', version, p_head, 'PAUSED' FROM paused;
    RETURN 'CI_NO_PROGRESS';
END;
$$;
REVOKE ALL ON FUNCTION reserve_ci_repair(uuid, bigint, bigint, integer, text, bigint, text, text, uuid, bigint,
    text, text, text) FROM PUBLIC;

-- Settlement is shared with the manual worker; separate entry points cannot settle each other's permits.
CREATE FUNCTION settle_fix_worker_attempt(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_status text, p_patch text, p_ci boolean
) RETURNS text LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    outcome text := p_status;
    repair_observation uuid;
    repair_workflow bigint;
BEGIN
    IF p_status IS NULL OR NOT (p_status IN ('DISABLED', 'NO_PATCH', 'PROPOSED', 'TIMED_OUT',
        'OUTPUT_LIMIT', 'WORKER_FAILED', 'CLEANUP_REQUIRED')
        OR (p_ci AND p_status IN ('NOT_REPRODUCED', 'TEST_FAILED', 'OUT_OF_SCOPE')))
        OR (p_status = 'PROPOSED') <> (p_patch IS NOT NULL) THEN
        RAISE EXCEPTION 'Invalid fix worker settlement' USING ERRCODE = '23514';
    END IF;

    IF p_status = 'PROPOSED' THEN
        -- Take the lifecycle lock before the state-row lock for CI proposals.
        IF p_ci THEN
            PERFORM pg_advisory_xact_lock(hashtextextended(
                'review-pr:' || p_installation || ':' || p_repository || ':' || p_pr, 0));
        END IF;
        IF NOT "${flyway:defaultSchema}".fix_worker_target_current(
            p_installation, p_repository, p_pr, p_head, p_operator) THEN
            outcome := 'STALE';
        ELSIF p_ci THEN
            SELECT repair_observation_id, repair_workflow_id INTO repair_observation, repair_workflow
            FROM "${flyway:defaultSchema}".fix_worker_attempts WHERE attempt_id = p_attempt;
            IF NOT "${flyway:defaultSchema}".fix_worker_ci_observation_current(
                p_installation, p_repository, p_pr, p_head, repair_observation, repair_workflow, true) THEN
                outcome := 'STALE';
            END IF;
        END IF;
    END IF;

    UPDATE "${flyway:defaultSchema}".fix_worker_attempts
        SET status = outcome, patch_sha256 = CASE WHEN outcome = 'PROPOSED' THEN p_patch END,
            finished_at = clock_timestamp()
        WHERE attempt_id = p_attempt AND status = 'RUNNING'
            AND (repair_observation_id IS NOT NULL) = p_ci
            AND (installation_id, repository_id, pr_number, head_sha, operator_id, operator_role) =
                (p_installation, p_repository, p_pr, p_head, p_operator, session_user);
    IF FOUND THEN RETURN outcome; END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION settle_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text, boolean)
    FROM PUBLIC;

CREATE OR REPLACE FUNCTION finish_fix_worker_attempt(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_status text, p_patch text
) RETURNS text LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT "${flyway:defaultSchema}".settle_fix_worker_attempt(
        p_attempt, p_installation, p_repository, p_pr, p_head, p_operator, p_status, p_patch, false);
$$;

CREATE FUNCTION finish_ci_repair(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_status text, p_patch text
) RETURNS text LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT "${flyway:defaultSchema}".settle_fix_worker_attempt(
        p_attempt, p_installation, p_repository, p_pr, p_head, p_operator, p_status, p_patch, true);
$$;
REVOKE ALL ON FUNCTION finish_ci_repair(uuid, bigint, bigint, integer, text, bigint, text, text) FROM PUBLIC;
