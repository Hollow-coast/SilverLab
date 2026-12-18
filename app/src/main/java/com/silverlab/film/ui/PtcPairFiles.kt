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
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal object PtcPairFiles {
    sealed interface Outcome {
        data class Ready(val report: PtcPairStats.Report): Outcome
        data class Refused(val reason: PtcProblem): Outcome
    }

    /** One transient SAF grant and one descriptor. No ImageDecoder, URL cache, stream copy or persistent grant. */
    suspend fun evaluate(resolver: ContentResolver, uri: Uri, primary: PtcPrimary.Ready): Outcome =
        suspendCancellableCoroutine { continuation ->
            val signal=CancellationSignal()
            val opened=AtomicReference<ParcelFileDescriptor?>()
            fun close() { try { opened.getAndSet(null)?.close() } catch (_: Exception) {} }
            fun active() { if(!continuation.isActive) throw CancellationException() }
            continuation.invokeOnCancellation {
                close()
                // Cancels even a still-pending provider open without doing Binder work on the UI thread.
                Dispatchers.IO.dispatch(continuation.context) { runCatching { signal.cancel() } }
            }
            Dispatchers.IO.dispatch(continuation.context) {
                val result=try {
                    active()
                    if (uri.scheme!=ContentResolver.SCHEME_CONTENT) denyPtc(PtcProblem.UNREADABLE)
                    val handle=resolver.openFileDescriptor(uri,"r",signal) ?: denyPtc(PtcProblem.UNREADABLE)
                    opened.set(handle)
                    active()
                    val fd=handle.fileDescriptor
                    val initial=Os.fstat(fd)
                    val fileBytes=handle.statSize
                    if (!OsConstants.S_ISREG(initial.st_mode) || fileBytes < 0 || fileBytes != initial.st_size)
                        denyPtc(PtcProblem.UNREADABLE)
                    if (fileBytes !in 16..PtcDngReader.MAX_BYTES) denyPtc(PtcProblem.STORAGE)
                    val source=object:PtcReadAt {
                        override val size=fileBytes
                        override fun readFully(offset: Long,target: ByteArray,length: Int) {
                            if (length !in 0..target.size || offset < 0 || offset > size-length)
                                denyPtc(PtcProblem.STORAGE)
                            var at=0
                            while(at<length) {
                                active()
                                val n=Os.pread(fd,target,at,length-at,offset+at)
                                if(n<=0) denyPtc(PtcProblem.STORAGE)
                                at+=n
                            }
                        }
                    }
                    val report=PtcPairStats.evaluate(primary,source,::active)
                    val after=Os.fstat(fd)
                    if (after.st_size!=initial.st_size || after.st_dev!=initial.st_dev ||
                        after.st_ino!=initial.st_ino || after.st_mtim!=initial.st_mtim ||
                        after.st_ctim!=initial.st_ctim) denyPtc(PtcProblem.UNREADABLE)
                    Outcome.Ready(report)
                } catch (e:PtcDenied) {
                    Outcome.Refused(e.reason)
                } catch (_:CancellationException) {
                    null
                } catch (_:Exception) {
                    Outcome.Refused(PtcProblem.UNREADABLE)
                } finally {
                    close()
                }
                if (result!=null && continuation.isActive) continuation.resume(result)
            }
        }
}
