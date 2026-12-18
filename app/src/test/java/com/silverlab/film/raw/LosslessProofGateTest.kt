package com.silverlab.film.raw

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LosslessProofGateTest {
    private val mosaic = ShortArray(4)
    private val verdict = RawCodeLevels.Verified(
        RawCodeLevels.Origin.DNG_DECLARED, CfaPattern.RGGB, RawCodeLevels.Region.full(2, 2),
        4095, List(4) { 0.0 }, null
    )

    @Test fun simultaneousReopenSharesTerminalProofAndRejectsOtherPlane() {
        val executor = Executors.newFixedThreadPool(2)
        val witnessed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val proofs = AtomicInteger()
        val pending = RawCodeLevels.LosslessPending(mosaic) {
            proofs.incrementAndGet()
            witnessed.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            verdict
        }
        try {
            val first = executor.submit<RawCodeLevels> { pending.verify(mosaic) {} }
            assertTrue(witnessed.await(5, TimeUnit.SECONDS))
            val checks = AtomicInteger()
            val second = executor.submit<RawCodeLevels> {
                pending.verify(mosaic) { if (checks.incrementAndGet() >= 2) waiting.countDown() }
            }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertEquals(1, proofs.get())
            assertFalse(second.isDone)
            assertEquals(RawCodeLevels.Unavailable(RawCodeLevels.Reason.STORAGE),
                pending.verify(mosaic.copyOf()) {})
            release.countDown()
            assertSame(verdict, first.get(5, TimeUnit.SECONDS))
            assertSame(verdict, second.get(5, TimeUnit.SECONDS))
            assertSame(verdict, pending.verify(mosaic) {})
            assertEquals(1, proofs.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun cancellingTheWaitingReopenDoesNotRestartOrCancelTheOwner() {
        val executor = Executors.newFixedThreadPool(2)
        val witnessed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waitChecks = AtomicInteger()
        val proofs = AtomicInteger()
        val pending = RawCodeLevels.LosslessPending(mosaic) {
            proofs.incrementAndGet()
            witnessed.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            verdict
        }
        try {
            val owner = executor.submit<RawCodeLevels> { pending.verify(mosaic) {} }
            assertTrue(witnessed.await(5, TimeUnit.SECONDS))
            val waiting = executor.submit<Boolean> {
                try {
                    pending.verify(mosaic) { if (waitChecks.incrementAndGet() == 2) throw CancellationException() }
                    false
                } catch (_: CancellationException) { true }
            }
            assertTrue(waiting.get(5, TimeUnit.SECONDS))
            assertEquals(1, proofs.get())
            assertFalse(owner.isDone)
            release.countDown()
            assertSame(verdict, owner.get(5, TimeUnit.SECONDS))
            assertSame(verdict, pending.verify(mosaic) {})
            assertEquals(1, proofs.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun cancellingTheOwnerDoesNotCacheItsPartialProof() {
        val proofs = AtomicInteger()
        val cancelInProof = AtomicBoolean()
        val pending = RawCodeLevels.LosslessPending(mosaic) { checkActive ->
            if (proofs.incrementAndGet() == 1) cancelInProof.set(true)
            checkActive()
            verdict
        }
        assertThrows(CancellationException::class.java) {
            pending.verify(mosaic) { if (cancelInProof.get()) throw CancellationException() }
        }
        assertSame(verdict, pending.verify(mosaic) {})
        assertSame(verdict, pending.verify(mosaic) {})
        assertEquals(2, proofs.get())
    }

    @Test fun completedRefusalAlsoSharesAndStopsFurtherProofRuns() {
        val count = AtomicInteger()
        val refusal = RawCodeLevels.Unavailable(RawCodeLevels.Reason.STORAGE)
        val pending = RawCodeLevels.LosslessPending(mosaic) { count.incrementAndGet(); refusal }
        assertSame(refusal, pending.verify(mosaic) {})
        assertSame(refusal, pending.verify(mosaic) {})
        assertEquals(1, count.get())
    }
}
