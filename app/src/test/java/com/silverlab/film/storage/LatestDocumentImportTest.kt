package com.silverlab.film.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LatestDocumentImportTest {
    private sealed interface Opened {
        data class Raw(val label: String) : Opened
        data class Negative(val label: String) : Opened
    }

    /** Keep an old read alive even after it was cancelled, like a blocking provider. */
    private class Read {
        val started = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Opened>()
        suspend fun run(): Opened = withContext(NonCancellable) {
            started.complete(Unit)
            pending.await()
        }
        fun succeed(result: Opened) { check(pending.complete(result)) }
        fun fail(error: Exception) { check(pending.completeExceptionally(error)) }
        fun releaseForCleanup() { pending.complete(Opened.Raw("cleanup")) }
    }

    private class Harness(val scope: CoroutineScope) {
        val reads = mapOf("A" to Read(), "B" to Read())
        var displayed: Opened? = Opened.Raw("existing")
        var error: Exception? = null
        var filesBusy = false
        var cameraOrRollBusy = false
        val busy: Boolean get() = filesBusy || cameraOrRollBusy
        val publications = ArrayList<Opened>()
        val failures = ArrayList<Exception>()
        var starts = 0
        var finishes = 0
        val owner = LatestDocumentImport<String, Opened>(
            scope,
            read = { reads.getValue(it).run() },
            onStarted = { starts++; filesBusy = true; error = null },
            onOpened = { publications += it; displayed = it },
            onFailure = { failures += it; error = it },
            onFinished = { finishes++; filesBusy = false }
        )

        suspend fun start(name: String): Job {
            val existing = scope.coroutineContext[Job]!!.children.toSet()
            owner.select(name)
            reads.getValue(name).started.await()
            return scope.coroutineContext[Job]!!.children.single { it !in existing }
        }
    }

    private fun scenario(block: suspend Harness.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val harness = Harness(scope)
            try {
                harness.block()
            } finally {
                harness.owner.cancel()
                harness.reads.values.forEach { it.releaseForCleanup() }
                scope.cancel()
            }
        }
    }

    @Test
    fun onlyNewestResultIsPublishedInEitherRawOrNegativeOrder() {
        val raw = Opened.Raw("raw")
        val negative = Opened.Negative("negative")
        for ((stale, recent) in listOf(raw to negative, negative to raw)) scenario {
            val a = start("A")
            val b = start("B")
            assertTrue(a.isCancelled)
            reads.getValue("B").succeed(recent)
            b.join()
            reads.getValue("A").succeed(stale)
            a.join()
            assertSame(recent, displayed)
            assertEquals(listOf(recent), publications)
            assertEquals(2, starts)
            assertEquals(1, finishes)
            assertFalse(busy)
        }
    }

    @Test
    fun staleFailureAndFinallyCannotPublishOrClearNewRequestBusy() = scenario {
        val a = start("A")
        val b = start("B")
        reads.getValue("A").fail(IllegalStateException("old provider failure"))
        a.join()
        assertTrue(filesBusy)
        assertEquals(0, finishes)
        assertNull(error)
        assertTrue(failures.isEmpty())
        reads.getValue("B").succeed(Opened.Negative("current"))
        b.join()
        assertEquals(Opened.Negative("current"), displayed)
        assertEquals(1, finishes)
        assertFalse(filesBusy)
    }

    @Test
    fun latestUnsupportedOrCorruptSelectionReportsItsErrorAndDoesNotReviveAnOlderRequest() {
        for (errorFromSelected in listOf(
            IllegalArgumentException("Negative checksum or file length mismatch"),
            IllegalStateException("Unsupported RAW")
        )) scenario {
            val a = start("A")
            val b = start("B")
            reads.getValue("B").fail(errorFromSelected)
            b.join()
            reads.getValue("A").succeed(Opened.Raw("stale"))
            a.join()
            // Coroutine stack-trace recovery may copy the exception at a suspend boundary.
            assertEquals(errorFromSelected::class.java, error?.javaClass)
            assertEquals(errorFromSelected.message, error?.message)
            assertSame(error, failures.single())
            assertEquals(Opened.Raw("existing"), displayed)
            assertTrue(publications.isEmpty())
            assertEquals(1, finishes)
        }
    }

    @Test
    fun leavingDarkroomCancelsEvenANoncooperatingReadWithoutReopeningOrChangingOtherBusy() = scenario {
        cameraOrRollBusy = true
        val a = start("A")
        owner.cancel()
        displayed = null // Darkroom close applies after invalidating Files ownership.
        assertTrue(busy)
        assertFalse(filesBusy)
        reads.getValue("A").succeed(Opened.Raw("late"))
        a.join()
        assertNull(displayed)
        assertEquals(1, finishes)
        assertTrue(busy)
    }

    @Test
    fun nullPickerResultLeavesCurrentFrameAndPriorSelectedImportAlone() = scenario {
        owner.select(null)
        assertEquals(0, starts)
        val a = start("A")
        owner.select(null)
        assertTrue(a.isActive)
        assertEquals(1, starts)
        assertEquals(Opened.Raw("existing"), displayed)
        reads.getValue("A").succeed(Opened.Negative("A"))
        a.join()
        owner.select(null)
        assertEquals(Opened.Negative("A"), displayed)
        assertEquals(1, finishes)
        assertFalse(filesBusy)
    }

    @Test
    fun immediateCompletionStillFinishesExactlyOnceAndDisposedScopeIgnoresSelections() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        var result: String? = null
        var ends = 0
        val owner = LatestDocumentImport(scope, { input: String -> input }, {}, { result = it }, { throw it }, { ends++ })
        owner.select("first")
        assertEquals("first", result)
        assertEquals(1, ends)
        owner.cancel()
        owner.select("second")
        assertEquals("second", result)
        assertEquals(2, ends)
        scope.cancel()
        owner.select("after disposal")
        assertEquals("second", result)
        assertEquals(2, ends)
    }

    @Test
    fun checkingStreamPreservesAllBytesAndAllowsCancellationBeforeAnotherRead() {
        val source = ByteArray(210_927) { (it * 73 + it / 257).toByte() }
        var reads = 0
        val stream = object : ByteArrayInputStream(source) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                assertTrue("largest read request: $len", len <= 64 * 1024)
                return super.read(b, off, len)
            }
        }
        var checks = 0
        val wrapped = stream.withImportReadChecks { checks++ }
        val first = ByteArray(source.size)
        assertEquals(64 * 1024, wrapped.read(first))
        val reconstructed = ByteArrayOutputStream()
        reconstructed.write(first, 0, 64 * 1024)
        reconstructed.write(wrapped.read())
        wrapped.copyTo(reconstructed)
        assertArrayEquals(source, reconstructed.toByteArray())
        assertEquals(reads + 1, checks) // Including read() of the scalar above.

        val marker = CancellationException("cancel before the second provider read")
        var allowed = 1
        val cancel = ByteArrayInputStream(source).withImportReadChecks { if (allowed-- == 0) throw marker }
        assertEquals(64 * 1024, cancel.read(first))
        assertSame(marker, assertThrows(CancellationException::class.java) { cancel.read(first) })
    }

    @Test
    fun sld1FullReadKeepsItsPayloadChecksAndIsCooperative() {
        val meta = NegativeArchive.Metadata(257, 259, 875, -333)
        val rows = NegativeArchive.Rows(meta)
        for (y in 0 until meta.height) rows.append(y) { x -> ((x + 7 * y) % 481) / 120f }
        val encoded = ByteArrayOutputStream().also { rows.finish().write(it) }.toByteArray()
        val decoded = NegativeArchive.read(ByteArrayInputStream(encoded).withImportReadChecks {})
        assertEquals(meta, decoded.meta)
        assertEquals(NegativeArchive.quantize((((256 + 7 * 258) % 481) / 120f).toDouble()), decoded.codeAt(256, 258))
        val marker = CancellationException("stop during SLD1 payload")
        var nativeChecks = 0
        val input = ByteArrayInputStream(encoded).withImportReadChecks { if (++nativeChecks == 3) throw marker }
        assertSame(marker, assertThrows(CancellationException::class.java) { NegativeArchive.read(input) })
        encoded[encoded.lastIndex] = (encoded.last().toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            NegativeArchive.read(ByteArrayInputStream(encoded).withImportReadChecks {})
        }
    }
}
