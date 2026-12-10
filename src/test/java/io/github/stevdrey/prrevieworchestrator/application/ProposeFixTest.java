package io.github.stevdrey.prrevieworchestrator.application;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Attempts;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Result;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Worker;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.io.ByteArrayInputStream;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ProposeFixTest {
    private final RepositoryScope scope = new RepositoryScope(101, 1001);
    private final byte[] source = {1, 2, 3};
    private final Approval approval = new Approval(new PullRequestId(scope, 7), "a".repeat(40), 123,
            ProposeFix.sha256(source), "sha256:" + "b".repeat(64));
    private final Attempts attempts = mock(Attempts.class);
    private final Worker worker = mock(Worker.class);
    private final AtomicBoolean permit = new AtomicBoolean(true);
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private final ProposeFix service = new ProposeFix(new RepositoryAuthorization(Set.of(scope),
            ignored -> authorized.get()), attempts, worker, permit::get);

    @Test
    void disabledAndUnauthorizedRequestsDoNotReadSourceOrStartWorkers() throws Exception {
        var unreadable = new ByteArrayInputStream(source) {
            @Override
            public int read(byte[] b, int off, int len) {
                throw new AssertionError("Source must not be read");
            }
            @Override
            public byte[] readNBytes(int len) {
                throw new AssertionError("Source must not be read");
            }
        };
        permit.set(false);
        assertEquals(DISABLED, service.execute(approval, unreadable).status());
        permit.set(true);
        authorized.set(false);
        assertThrows(AuthorizationDenied.class, () -> service.execute(approval, unreadable));
        verifyNoInteractions(attempts, worker);
    }

    @Test
    void refusesMismatchedArchiveAndDuplicateReservation() throws Exception {
        assertEquals(REJECTED, service.execute(approval, new ByteArrayInputStream(new byte[] {9})).status());
        verifyNoInteractions(attempts);
        assertEquals(REJECTED, service.execute(approval, new ByteArrayInputStream(source)).status());
        verify(attempts).reserve(any(), eq(approval));
        verifyNoInteractions(worker);
    }

    @Test
    void outputIsBoundToAcceptedAttemptAndDiscardedIfCurrentScopeMoves() throws Exception {
        byte[] patch = {4, 5, 6};
        when(attempts.reserve(any(), eq(approval))).thenReturn(true);
        when(worker.run(any(), eq(approval.imageId()), eq(source), any())).thenReturn(new Result(PROPOSED, patch));
        when(attempts.finish(any(), eq(approval), eq(PROPOSED), eq(ProposeFix.sha256(patch)))).thenReturn(STALE);

        var result = service.execute(approval, new ByteArrayInputStream(source));
        assertEquals(STALE, result.status());
        assertNull(result.patch());
        var order = inOrder(attempts, worker);
        var id = org.mockito.ArgumentCaptor.forClass(java.util.UUID.class);
        order.verify(attempts).reserve(id.capture(), eq(approval));
        order.verify(worker).run(eq(id.getValue()), eq(approval.imageId()), eq(source), any());
        order.verify(attempts).finish(eq(id.getValue()), eq(approval), eq(PROPOSED), eq(ProposeFix.sha256(patch)));
    }

    @Test
    void killSwitchAfterExecutionPreventsPatchRelease() throws Exception {
        when(attempts.reserve(any(), eq(approval))).thenReturn(true);
        when(worker.run(any(), any(), any(), any())).thenAnswer(call -> {
            permit.set(false);
            return new Result(PROPOSED, new byte[] {4});
        });
        when(attempts.finish(any(), eq(approval), eq(DISABLED), isNull())).thenReturn(DISABLED);
        assertEquals(DISABLED, service.execute(approval, new ByteArrayInputStream(source)).status());
    }

    @Test
    void killSwitchDuringSettlementWithholdsThePatchWithoutResettling() throws Exception {
        var entered = new CountDownLatch(1);
        var settled = new CountDownLatch(1);
        byte[] patch = {4};
        when(attempts.reserve(any(), eq(approval))).thenReturn(true);
        when(worker.run(any(), any(), any(), any())).thenReturn(new Result(PROPOSED, patch));
        when(attempts.finish(any(), eq(approval), eq(PROPOSED), eq(ProposeFix.sha256(patch)))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(settled.await(5, TimeUnit.SECONDS));
            return PROPOSED;
        });
        var execution = new FutureTask<>(() -> service.execute(approval, new ByteArrayInputStream(source)));
        Thread.startVirtualThread(execution);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            permit.set(false);
        } finally {
            settled.countDown();
        }
        assertEquals(new Result(DISABLED), execution.get(5, TimeUnit.SECONDS));
        verify(attempts, times(1)).finish(any(), eq(approval), eq(PROPOSED), eq(ProposeFix.sha256(patch)));
        verify(attempts, times(1)).finish(any(), any(), any(), any());
    }

    @Test
    void releasesAnAcceptedPatchWhileEnabled() throws Exception {
        byte[] patch = {4};
        when(attempts.reserve(any(), eq(approval))).thenReturn(true);
        when(worker.run(any(), any(), any(), any())).thenReturn(new Result(PROPOSED, patch));
        when(attempts.finish(any(), eq(approval), eq(PROPOSED), eq(ProposeFix.sha256(patch)))).thenReturn(PROPOSED);
        var result = service.execute(approval, new ByteArrayInputStream(source));
        assertEquals(PROPOSED, result.status());
        assertArrayEquals(patch, result.patch());
    }

    @Test
    void killSwitchDuringSettlementPreservesUncertainCleanup() throws Exception {
        when(attempts.reserve(any(), eq(approval))).thenReturn(true);
        when(worker.run(any(), any(), any(), any())).thenReturn(new Result(CLEANUP_REQUIRED));
        when(attempts.finish(any(), eq(approval), eq(CLEANUP_REQUIRED), isNull())).thenAnswer(call -> {
            permit.set(false);
            return CLEANUP_REQUIRED;
        });
        assertEquals(new Result(CLEANUP_REQUIRED), service.execute(approval, new ByteArrayInputStream(source)));
    }
}
