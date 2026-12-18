package com.silverlab.film.ui

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.silverlab.film.raw.DensityPrimary
import com.silverlab.film.raw.DngDensityProfile
import com.silverlab.film.raw.PtcDenied
import com.silverlab.film.raw.PtcDngReader
import com.silverlab.film.raw.PtcProblem
import com.silverlab.film.raw.PtcReadAt
import com.silverlab.film.raw.denyPtc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CancellationException
import kotlin.coroutines.resume

internal object DensityProfileFiles {
    sealed interface Outcome {
        data class Ready(val report: DngDensityProfile.Report) : Outcome
        data class RefusedInput(val reason: PtcProblem) : Outcome
        data class RefusedProfile(val result: DngDensityProfile.Refused) : Outcome
    }

    /** A scoped Files transport. The worker, not the cancellation callback, owns both FDs. */
    suspend fun evaluate(
        resolver: ContentResolver, open: Uri, dark: Uri, owned: DensityPrimary.Ready,
    ): Outcome = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        fun active() {
            if (!continuation.isActive) throw CancellationException()
        }
        continuation.invokeOnCancellation {
            // Cancel a still-pending provider request without Binder work on UI
            // and without closing an fd that the worker may be using in pread.
            Dispatchers.IO.dispatch(continuation.context) { runCatching { signal.cancel() } }
        }
        Dispatchers.IO.dispatch(continuation.context) {
            val result = try {
                active()
                if (open == dark) throw DngDensityProfile.Refused(DngDensityProfile.Problem.DUPLICATE)
                openFile(resolver, open, signal, ::active).use { o ->
                    openFile(resolver, dark, signal, ::active).use { b ->
                        if (o.sameFile(b)) throw DngDensityProfile.Refused(DngDensityProfile.Problem.DUPLICATE)
                        val value = DngDensityProfile.evaluate(owned, o, b, ::active)
                        o.verifyUnchanged()
                        b.verifyUnchanged()
                        active()
                        Outcome.Ready(value)
                    }
                }
            } catch (e: PtcDenied) {
                Outcome.RefusedInput(e.reason)
            } catch (e: DngDensityProfile.Refused) {
                Outcome.RefusedProfile(e)
            } catch (_: CancellationException) {
                // User/screen cancellation has already completed the continuation.
                // A provider that independently aborts an active request must
                // instead resume with a terminal refusal, not leave it pending.
                if (continuation.isActive) Outcome.RefusedInput(PtcProblem.UNREADABLE) else null
            } catch (_: Exception) {
                Outcome.RefusedInput(PtcProblem.UNREADABLE)
            }
            if (result != null && continuation.isActive) continuation.resume(result)
        }
    }

    private fun openFile(
        resolver: ContentResolver, uri: Uri, signal: CancellationSignal, active: () -> Unit,
    ): OwnedSource {
        active()
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) denyPtc(PtcProblem.UNREADABLE)
        val handle = resolver.openFileDescriptor(uri, "r", signal) ?: denyPtc(PtcProblem.UNREADABLE)
        try {
            active()
            return OwnedSource(handle, active)
        } catch (error: Exception) {
            runCatching { handle.close() }
            throw error
        }
    }

    private class OwnedSource(
        private val handle: ParcelFileDescriptor, private val active: () -> Unit,
    ) : AutoCloseable, PtcReadAt {
        private val fd = handle.fileDescriptor
        private val initial = Os.fstat(fd)
        override val size = handle.statSize

        init {
            if (!OsConstants.S_ISREG(initial.st_mode) || size < 0 || size != initial.st_size)
                denyPtc(PtcProblem.UNREADABLE)
            if (size !in 16..PtcDngReader.MAX_BYTES) denyPtc(PtcProblem.STORAGE)
        }

        override fun readFully(offset: Long, target: ByteArray, length: Int) {
            if (length !in 0..target.size || offset < 0 || offset > size - length) denyPtc(PtcProblem.STORAGE)
            var done = 0
            while (done < length) {
                active()
                val n = Os.pread(fd, target, done, length - done, offset + done)
                if (n <= 0) denyPtc(PtcProblem.STORAGE)
                done += n
            }
        }

        fun sameFile(other: OwnedSource): Boolean =
            initial.st_dev == other.initial.st_dev && initial.st_ino == other.initial.st_ino

        fun verifyUnchanged() {
            active()
            val after = Os.fstat(fd)
            // Public Android struct times may have only second resolution.
            // This is a consistency check, not proof against all in-place edits.
            if (after.st_size != initial.st_size || after.st_dev != initial.st_dev ||
                after.st_ino != initial.st_ino || after.st_mtim != initial.st_mtim ||
                after.st_ctim != initial.st_ctim) denyPtc(PtcProblem.UNREADABLE)
        }

        override fun close() { handle.close() }
    }
}
