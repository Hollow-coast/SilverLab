package com.silverlab.film.ui

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.silverlab.film.raw.PtcDenied
import com.silverlab.film.raw.PtcDngReader
import com.silverlab.film.raw.PtcPairStats
import com.silverlab.film.raw.PtcPrimary
import com.silverlab.film.raw.PtcProblem
import com.silverlab.film.raw.PtcReadAt
import com.silverlab.film.raw.denyPtc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CancellationException
import kotlin.coroutines.resume

internal object PtcPairFiles {
    sealed interface Outcome {
        data class Ready(val report: PtcPairStats.Report): Outcome
        data class Refused(val reason: PtcProblem): Outcome
    }

    internal interface ScopedPairSource : PtcReadAt, AutoCloseable {
        fun verifyUnchanged()
    }

    /** One transient SAF grant and descriptor. No ImageDecoder, URL cache or persistent grant. */
    suspend fun evaluate(resolver: ContentResolver, uri: Uri, primary: PtcPrimary.Ready): Outcome {
        val signal=CancellationSignal()
        return evaluateScoped(primary,open={ active ->
            active()
            if (uri.scheme!=ContentResolver.SCHEME_CONTENT) denyPtc(PtcProblem.UNREADABLE)
            val handle=resolver.openFileDescriptor(uri,"r",signal) ?: denyPtc(PtcProblem.UNREADABLE)
            try {
                active()
                OwnedSource(handle,active)
            } catch (failure:Exception) {
                runCatching {handle.close()}
                throw failure
            }
        },cancelOpen={signal.cancel()})
    }

    /** Controlled fake-provider tests use this same worker lifetime. */
    internal suspend fun evaluateScoped(
        primary: PtcPrimary.Ready, open: (() -> Unit) -> ScopedPairSource, cancelOpen: () -> Unit,
    ): Outcome = suspendCancellableCoroutine { continuation ->
        fun active() {if (!continuation.isActive) throw CancellationException()}
        continuation.invokeOnCancellation {
            // A pending provider open may be cancelled. Only the worker's
            // finally closes its descriptor; never race an in-flight pread.
            Dispatchers.IO.dispatch(continuation.context) {runCatching {cancelOpen()}}
        }
        Dispatchers.IO.dispatch(continuation.context) {
            val result = try {
                active()
                open(::active).use { source ->
                    active()
                    val report=PtcPairStats.evaluate(primary,source,::active)
                    source.verifyUnchanged()
                    active()
                    Outcome.Ready(report)
                }
            } catch (e:PtcDenied) {
                Outcome.Refused(e.reason)
            } catch (_:CancellationException) {
                // Provider abort while the UI request is still active has a
                // terminal outcome; true UI cancellation has already resumed.
                if (continuation.isActive) Outcome.Refused(PtcProblem.UNREADABLE) else null
            } catch (_:Exception) {
                Outcome.Refused(PtcProblem.UNREADABLE)
            }
            if (result!=null && continuation.isActive) continuation.resume(result)
        }
    }

    private class OwnedSource(private val handle:ParcelFileDescriptor,private val active:()->Unit): ScopedPairSource {
        private val fd=handle.fileDescriptor
        private val initial=Os.fstat(fd)
        override val size=handle.statSize

        init {
            if (!OsConstants.S_ISREG(initial.st_mode) || size<0 || size!=initial.st_size)
                denyPtc(PtcProblem.UNREADABLE)
            if (size !in 16..PtcDngReader.MAX_BYTES) denyPtc(PtcProblem.STORAGE)
        }

        override fun readFully(offset:Long,target:ByteArray,length:Int) {
            if (length !in 0..target.size || offset<0 || offset>size-length) denyPtc(PtcProblem.STORAGE)
            var at=0
            while (at<length) {
                active()
                val n=Os.pread(fd,target,at,length-at,offset+at)
                if (n<=0) denyPtc(PtcProblem.STORAGE)
                at+=n
            }
        }

        override fun verifyUnchanged() {
            active()
            val after=Os.fstat(fd)
            // Public Android stat times may only have second resolution.
            if (after.st_size!=initial.st_size || after.st_dev!=initial.st_dev ||
                after.st_ino!=initial.st_ino || after.st_mtim!=initial.st_mtim ||
                after.st_ctim!=initial.st_ctim) denyPtc(PtcProblem.UNREADABLE)
        }

        override fun close() {handle.close()}
    }
}
