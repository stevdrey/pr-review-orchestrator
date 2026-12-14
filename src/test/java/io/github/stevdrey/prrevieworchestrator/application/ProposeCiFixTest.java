package io.github.stevdrey.prrevieworchestrator.application;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Admission.RESERVED;
import static io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Stage.*;
import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Repair;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Stage;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Result;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProposeCiFixTest {
    private static final RepositoryScope SCOPE = new RepositoryScope(101, 1001);
    private static final byte[] SOURCE = ascii("source fixture");
    private static final String TEXT_PATCH = """
            diff --git a/src/main.txt b/src/main.txt
            index 3367afd..3e75765 100644
            --- a/src/main.txt
            +++ b/src/main.txt
            @@ -1 +1 @@
            -old
            +new
            """;
    private static final byte[] PATCH = ascii(TEXT_PATCH);
    private final Repair repair = new Repair(
            new Approval(new PullRequestId(SCOPE, 7), "a".repeat(40), 123, ProposeFix.sha256(SOURCE),
                    "sha256:" + "b".repeat(64)),
            UUID.randomUUID(), 45, ProposeCiFix.Diagnosis.TEST_FAILURE, "regression_45",
            "sha256:" + "c".repeat(64), Set.of("src/main.txt"));
    private final List<Stage> stages = new ArrayList<>();
    private ProposeCiFix.Admission admission = RESERVED;
    private Status settled;
    private String patchHash;
    private boolean enabled = true;
    private boolean denied;
    private boolean stale;
    private boolean revokedDuringSettlement;
    private int reservations;
    private Result baseline = new Result(CI_REPRODUCED);
    private Result proposal = new Result(PROPOSED, PATCH);
    private Result patched = new Result(CI_VERIFIED);
    private final ProposeCiFix executor = new ProposeCiFix(
            new RepositoryAuthorization(Set.of(SCOPE), scope -> !denied), new ProposeCiFix.Attempts() {
                @Override
                public ProposeCiFix.Admission reserve(UUID id, Repair approved) {
                    reservations++;
                    assertSame(repair, approved);
                    return admission;
                }

                @Override
                public Status finish(UUID id, Repair approved, Status status, String sha) {
                    settled = status;
                    patchHash = sha;
                    if (revokedDuringSettlement) enabled = false;
                    return stale ? STALE : status;
                }
            }, this::runStage, () -> enabled);

    @Test
    void releasesOnlyTheScopedPatchThatReproducedThenPassedOnTheSameSource() throws IOException {
        var result = execute();
        assertEquals(List.of(BASELINE, PROPOSE, PATCHED), stages);
        assertEquals(PROPOSED, settled);
        assertEquals(ProposeFix.sha256(PATCH), patchHash);
        assertArrayEquals(PATCH, result.patch());
    }

    @Test
    void doesNotLaunchForDeniedScopeDigestMismatchOrRepeatedFailure() throws IOException {
        denied = true;
        assertThrows(AuthorizationDenied.class, this::execute);
        denied = false;
        assertEquals(REJECTED, executor.execute(repair, new ByteArrayInputStream(ascii("wrong"))).status());
        assertEquals(0, reservations);
        admission = ProposeCiFix.Admission.CI_NO_PROGRESS;
        assertEquals(ProposeFix.Status.CI_NO_PROGRESS, execute().status());
        assertTrue(stages.isEmpty());
        assertNull(settled);
    }

    @Test
    void requiresBaselineFailureBeforeRequestingProposal() throws IOException {
        baseline = new Result(NOT_REPRODUCED);
        assertEquals(NOT_REPRODUCED, execute().status());
        assertEquals(List.of(BASELINE), stages);
        assertNull(patchHash);
    }

    @Test
    void skipsPatchedVerificationWhenTheProposerReturnsNothing() throws IOException {
        proposal = new Result(NO_PATCH);
        assertEquals(NO_PATCH, execute().status());
        assertEquals(List.of(BASELINE, PROPOSE), stages);
        assertNull(patchHash);
    }

    @Test
    void stopsBeforeProposalIfBaselineCleanupIsUncertain() throws IOException {
        baseline = new Result(CLEANUP_REQUIRED);
        assertEquals(CLEANUP_REQUIRED, execute().status());
        assertEquals(CLEANUP_REQUIRED, settled);
        assertEquals(List.of(BASELINE), stages);
        assertNull(patchHash);
    }

    @Test
    void fingerprintsTheApprovedWorkflowDiagnosisAndProfileAcrossObservations() {
        assertEquals(repair.fingerprint(), failureCategory(45, repair.diagnosis(), "regression_45").fingerprint());
        assertNotEquals(repair.fingerprint(), failureCategory(46, repair.diagnosis(), "regression_45").fingerprint());
        assertNotEquals(repair.fingerprint(), failureCategory(45, repair.diagnosis(), "another_profile").fingerprint());
        assertNotEquals(repair.fingerprint(), failureCategory(45, ProposeCiFix.Diagnosis.BUILD_FAILURE,
                "regression_45").fingerprint());
    }

    private Repair failureCategory(long workflow, ProposeCiFix.Diagnosis diagnosis, String profile) {
        return new Repair(repair.source(), UUID.randomUUID(), workflow, diagnosis, profile, repair.verifierImage(),
                repair.files());
    }

    @Test
    void verifiesThatTheVerifierCannotReturnAPatchInsteadOfAResult() throws IOException {
        patched = new Result(PROPOSED, PATCH);
        var result = execute();
        assertEquals(WORKER_FAILED, result.status());
        assertNull(result.patch());
        assertNull(patchHash);
    }

    @Test
    void withholdsPatchWhenVerificationFailsOrCleanupIsUncertain() throws IOException {
        for (var status : List.of(TEST_FAILED, CLEANUP_REQUIRED)) {
            patched = new Result(status);
            var result = execute();
            assertEquals(status, result.status());
            assertEquals(status, settled);
            assertNull(result.patch());
            assertNull(patchHash);
        }
    }

    @Test
    void withholdsVerifiedPatchWhenSettlementOrKillSwitchRejectsRelease() throws IOException {
        stale = true;
        assertEquals(STALE, execute().status());
        stale = false;
        revokedDuringSettlement = true;
        var result = execute();
        assertEquals(DISABLED, result.status());
        assertNull(result.patch());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other", "traversal", "mode", "rename", "binary", "extra", "truncated", "quoted", "no-newline"})
    void rejectsUnsupportedEditsBeforeRunningPatchedTests(String variant) throws IOException {
        String candidate = switch (variant) {
            case "other" -> TEXT_PATCH.replace("src/main.txt", "src/other.txt");
            case "traversal" -> TEXT_PATCH.replace("src/main.txt", "src/../../outside");
            case "mode" -> TEXT_PATCH.replace("100644", "100755");
            case "rename" -> TEXT_PATCH.replace("index ", "rename from src/main.txt\nrename to src/other.txt\nindex ");
            case "binary" -> TEXT_PATCH.substring(0, TEXT_PATCH.indexOf("---")) + "GIT binary patch\n";
            case "extra" -> TEXT_PATCH + TEXT_PATCH.replace("src/main.txt", "src/other.txt");
            case "truncated" -> TEXT_PATCH.replace("+new\n", "");
            case "quoted" -> TEXT_PATCH.replace("b/src/main.txt", "\"b/src/main.txt\"");
            case "no-newline" -> TEXT_PATCH + "\\ No newline at end of file\n";
            default -> throw new AssertionError(variant);
        };
        proposal = new Result(PROPOSED, ascii(candidate));
        assertEquals(OUT_OF_SCOPE, execute().status());
        assertEquals(List.of(BASELINE, PROPOSE), stages);
        assertNull(patchHash);
    }

    private Result execute() throws IOException {
        return executor.execute(repair, new ByteArrayInputStream(SOURCE));
    }

    private Result runStage(UUID id, Stage stage, String image, byte[] source, byte[] payload,
            java.util.function.BooleanSupplier permitted) {
        stages.add(stage);
        assertTrue(permitted.getAsBoolean());
        assertArrayEquals(SOURCE, source);
        assertEquals(stage == PROPOSE ? repair.source().imageId() : repair.verifierImage(), image);
        return switch (stage) {
            case BASELINE -> {
                assertEquals(0, payload.length);
                yield baseline;
            }
            case PROPOSE -> {
                assertArrayEquals(ascii(repair.source().headSha() + "\n45\nTEST_FAILURE\nregression_45\nsrc/main.txt\n"), payload);
                yield proposal;
            }
            case PATCHED -> {
                assertArrayEquals(PATCH, payload);
                yield patched;
            }
        };
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
