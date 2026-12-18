package com.silverlab.film.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FilterInputStream
import java.io.InputStream

/** Call from the UI thread, using its composition scope for all state callbacks. */
internal class LatestDocumentImport<Selection : Any, Document : Any>(
    private val scope: CoroutineScope,
    private val read: suspend (Selection) -> Document,
    private val onStarted: () -> Unit,
    private val onOpened: (Document) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val onFinished: () -> Unit
) {
    private class Request { lateinit var job: Job }
    private var current: Request? = null

    fun select(selection: Selection?) {
        // Dismissing Files isn't a new selection and doesn't supersede pending work.
        if (selection == null || !scope.isActive) return
        val previous = current
        val request = Request()
        request.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val document = read(selection)
                if (current === request && isActive) onOpened(document)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current === request && isActive) onFailure(e)
            } finally {
                if (current === request) {
                    current = null
                    onFinished()
                }
            }
        }
        // Own the result before cancellation or a Main.immediate coroutine can run a callback.
        current = request
        onStarted()
        previous?.job?.cancel()
        request.job.start()
    }

    fun cancel() {
        val request = current ?: return
        current = null
        request.job.cancel()
        onFinished()
    }
}

/** A check between reads, not a document size limit or an interruption of a blocking provider. */
internal fun InputStream.withImportReadChecks(checkActive: () -> Unit): InputStream =
    object : FilterInputStream(this) {
        override fun read(): Int {
            checkActive()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkActive()
            return super.read(b, off, minOf(len, 64 * 1024))
        }
    }
