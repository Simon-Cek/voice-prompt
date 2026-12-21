package io.github.simoncek.voiceprompt.stt

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections

/**
 * Shared test doubles for the STT model-download tests ([ModelDownloadTest],
 * [NemotronModelManagerTest]): a local Range-capable HTTP server standing in for HuggingFace, and
 * a minimal cancellable [ProgressIndicator]. `internal` so both test classes in this package can
 * use them; extracted from ModelDownloadTest so the Nemotron pipeline reuses the same machinery
 * instead of cloning it.
 */

/**
 * A local HTTP server that stands in for HuggingFace: it honours `Range: bytes=N-` (206 / 416),
 * records every request it sees, and can be told to ignore ranges (always 200, full body) to
 * exercise the restart path.
 */
internal class RangeServer(private val payload: ByteArray) : AutoCloseable {

    class Recorded(val rangeHeader: String?)

    /** Every request this server saw, in order. */
    val requests = Collections.synchronizedList(mutableListOf<Recorded>())

    /** When true the server ignores Range and always serves the full body (200). */
    @Volatile
    var ignoreRange = false

    /**
     * When > 0 the body is released in 64 KB chunks, pausing this many ms between them, so a
     * test can cancel the client mid-stream (an in-memory body would otherwise be read to the
     * end before the cancel is noticed). 0 (the default) writes the whole body at once.
     */
    @Volatile
    var chunkDelayMs = 0

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val port: Int = server.address.port

    init {
        server.createContext("/") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            requests += Recorded(range)
            val send = { code: Int, from: Int, to: Int ->
                val body = payload.copyOfRange(from, to + 1)
                exchange.responseHeaders.add("Content-Length", body.size.toString())
                if (code == 206) exchange.responseHeaders.add("Content-Range", "bytes $from-$to/${payload.size}")
                exchange.sendResponseHeaders(code, body.size.toLong())
                exchange.responseBody.use { out ->
                    if (chunkDelayMs > 0) {
                        // Release in 64 KB chunks with a pause, so the client's read loop
                        // (and its per-iteration cancel check) progresses slowly enough for a
                        // test to land a cancel mid-stream.
                        val chunk = 64 * 1024
                        var offset = 0
                        while (offset < body.size) {
                            val n = minOf(chunk, body.size - offset)
                            out.write(body, offset, n)
                            out.flush()
                            offset += n
                            Thread.sleep(chunkDelayMs.toLong())
                        }
                    } else {
                        out.write(body)
                    }
                }
            }
            val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
            when {
                ignoreRange || range == null -> send(200, 0, payload.size - 1)
                start >= payload.size -> exchange.sendResponseHeaders(416, -1)
                else -> send(206, start, payload.size - 1)
            }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
    }
}

/** A minimal cancellable [ProgressIndicator] for driving a model download in tests. */
internal class FakeIndicator : ProgressIndicator {

    /** @Volatile: a test may flip this from another thread mid-download. */
    @Volatile
    var canceled = false
    private var fractionValue: Double = 0.0
    private var textValue: String? = null

    override fun start() {}
    override fun stop() {}
    override fun isRunning() = true
    override fun cancel() {
        canceled = true
    }

    override fun isCanceled() = canceled
    override fun setText(text: String?) {
        textValue = text
    }

    override fun getText(): String? = textValue
    override fun setText2(text: String?) {}
    override fun getText2(): String? = null
    override fun getFraction() = fractionValue
    override fun setFraction(fraction: Double) {
        fractionValue = fraction
    }

    override fun pushState() {}
    override fun popState() {}
    override fun isModal() = false
    override fun getModalityState() = ModalityState.NON_MODAL
    override fun setModalityProgress(indicator: ProgressIndicator?) {}
    override fun isIndeterminate(): Boolean = false
    override fun setIndeterminate(indeterminate: Boolean) {}
    override fun checkCanceled() {
        if (canceled) throw ProcessCanceledException()
    }

    override fun isPopupWasShown() = false
    override fun isShowing() = false
}