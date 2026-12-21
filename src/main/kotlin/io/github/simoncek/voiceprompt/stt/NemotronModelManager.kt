package io.github.simoncek.voiceprompt.stt

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The Nemotron 3.5 ASR model pipeline — a sibling of [ModelManager] (the whisper pipeline),
 * mirroring its hardened download path (fail-closed SHA-256 verification, HTTP Range resume,
 * cross-process locking, stale-part cleanup) for the Nemotron GGUF quants instead of whisper
 * `.bin` files. Kept self-contained on purpose: [ModelManager] is left untouched, exactly as
 * [TranscribeRuntime]/[TranscribeCliEngine] mirror their whisper counterparts.
 *
 * Differences from [ModelManager] (§5.4 of docs/nemotron-engine-plan.md):
 * - the models are GGUFs from `handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf`, pinned to an
 *   immutable commit and verified against the bundled `nemotron/SHA256SUMS` manifest;
 * - files land as `models/gguf-<id>.gguf` (parallel to whisper's `ggml-<id>.bin`, same directory —
 *   the two engines' models coexist, each manager listing only its own prefix);
 * - there is **no bundled model** (496–751 MB is too big to ship inside the plugin; the whisper
 *   `tiny.en` stays the zero-download default), so there is no `installBundledModel` here.
 *
 * [ModelManager.ModelOption] and [ModelManager.parseSha256Sums] are reused (same package) so the
 * settings rows render Nemotron models without changes and the manifest parser stays single-sourced.
 */
object NemotronModelManager {

    private val LOG = Logger.getInstance(NemotronModelManager::class.java)

    /**
     * Default model for a fresh Nemotron selection: the recommended quant. Unlike whisper there is
     * no bundled model — this one is not installed until the user downloads it (Settings → Speech
     * model), and dictation notifies clearly until then.
     */
    const val DEFAULT_MODEL = "nemotron-q4_k_m"

    /** A downloadable Nemotron quant. Reuses [ModelManager.ModelOption] so the settings rows render it unchanged. */
    val AVAILABLE_MODELS: List<ModelManager.ModelOption> = listOf(
        ModelManager.ModelOption("nemotron-q4_k_m", "Q4_K_M", "496 MB", "Multilingual · recommended balance"),
        ModelManager.ModelOption("nemotron-q8_0", "Q8_0", "751 MB", "Multilingual · highest quality, largest"),
    )

    /**
     * The exact commit of the `handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf` HuggingFace
     * repo that the pinned URLs and the `nemotron/SHA256SUMS` entries were captured from (review
     * N21: `resolve/main` tracks a moving branch, so the bytes — and the checksums — could change
     * under our feet). A commit is immutable, so bumping it is a deliberate release change: the
     * new commit and the refreshed manifest land together.
     */
    const val NEMOTRON_MODELS_REPO_COMMIT = "53ce288f69326b415aeef030cfcb02a08a8096dd"

    private const val MODELS_REPO = "handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf"

    /** True when [modelId] is a Nemotron quant — routes [io.github.simoncek.voiceprompt.download.ModelDownloadService]. */
    fun contains(modelId: String): Boolean = AVAILABLE_MODELS.any { it.id == modelId }

    /** The HuggingFace filename for [modelId]. */
    private fun hfFileName(modelId: String): String = when (modelId) {
        "nemotron-q4_k_m" -> "nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf"
        "nemotron-q8_0" -> "nemotron-3.5-asr-streaming-0.6b-Q8_0.gguf"
        // Unreachable for a real download: download() fails closed on a missing checksum first.
        else -> error("unknown Nemotron model id: $modelId")
    }

    fun downloadUrl(modelId: String): String =
        "https://huggingface.co/$MODELS_REPO/resolve/$NEMOTRON_MODELS_REPO_COMMIT/${hfFileName(modelId)}"

    /**
     * The SHA-256 checksum [modelId] must verify against, from the bundled `nemotron/SHA256SUMS`
     * manifest (review N21). The manifest ships with the plugin, so a model without an entry
     * cannot be downloaded at all (fail-closed).
     */
    fun expectedSha256(modelId: String): String? {
        val sums = bundledSums() ?: return null
        return ModelManager.parseSha256Sums(sums, "gguf-$modelId.gguf")
    }

    /** The bundled `nemotron/SHA256SUMS` manifest, or null when the plugin build ships none. */
    private fun bundledSums(): String? =
        javaClass.classLoader.getResourceAsStream("nemotron/SHA256SUMS")
            ?.use { input -> input.readBytes().decodeToString() }

    fun isInstalled(modelId: String): Boolean = Files.isRegularFile(modelFile(modelId))

    /** The shared models directory (same as whisper's — the two engines' models coexist by naming). */
    fun modelsDir(): Path = VoicePromptPaths.modelsDir()

    fun modelFile(modelId: String): Path = modelsDir().resolve("gguf-$modelId.gguf")

    fun resolveActive(customPath: String?, modelName: String): Path? {
        customPath?.takeIf { it.isNotBlank() }?.let { candidate ->
            val path = Paths.get(candidate)
            if (Files.isRegularFile(path)) return path
        }
        val default = modelFile(modelName)
        return if (Files.isRegularFile(default)) default else null
    }

    fun installedModels(): List<String> {
        val dir = modelsDir()
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it.startsWith("gguf-") && it.endsWith(".gguf") }
                .map { it.removePrefix("gguf-").removeSuffix(".gguf") }
                .sorted()
                .toList()
        }
    }

    // --- Test seams (house pattern, cf. ModelManager): point the download at a local server, a
    // temp dir, and a synthetic checksum so the resume/verification paths run offline. Null in
    // production — the real URLs, dir, and bundled manifest are used.
    internal @Volatile var urlForTest: ((modelId: String) -> String)? = null
    internal @Volatile var sha256ForTest: ((modelId: String) -> String?)? = null
    internal @Volatile var modelsDirForTest: (() -> Path)? = null

    private fun urlFor(modelId: String): String = urlForTest?.invoke(modelId) ?: downloadUrl(modelId)

    private fun sha256For(modelId: String): String? = sha256ForTest?.invoke(modelId) ?: expectedSha256(modelId)

    private fun modelsDirFor(): Path = modelsDirForTest?.invoke() ?: modelsDir()

    /**
     * Downloads [modelId] into the models directory and returns the installed file. Mirrors
     * [ModelManager.download]: fail-closed on a missing checksum, resumable via a deterministic
     * `.part` + HTTP Range, concurrency-safe via a cross-process lock, self-cleaning of stale
     * parts. Runs on a background thread; [indicator] is polled for cancellation.
     */
    fun download(modelId: String, indicator: ProgressIndicator, onPercent: ((Int) -> Unit)? = null): Path {
        val expected = sha256For(modelId)
            ?: throw IOException(
                "No SHA-256 checksum is listed for Nemotron model '$modelId' — " +
                    "refusing to download a model file we cannot verify.",
            )
        val dir = modelsDirFor()
        val target = dir.resolve("gguf-$modelId.gguf")
        Files.createDirectories(dir)
        cleanStaleParts(dir, exceptModelId = modelId)
        val lockFile = dir.resolve(target.fileName.toString() + ".download.lock")
        val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
            waitWhileLocked(channel, indicator)
            // Another IDE may have finished the download while we waited — the shared home means
            // the target can already be here.
            if (Files.isRegularFile(target)) return target
            val part = dir.resolve(target.fileName.toString() + ".part")
            downloadInto(part, urlFor(modelId), indicator, onPercent)
            // Verify integrity before moving the file into place: a truncated or corrupted model
            // would otherwise fail later, during transcription, with no hint of why.
            val actual = sha256(part)
            if (actual != expected) {
                // The whole file is here and it is the wrong bytes — resuming would just re-fail,
                // so delete it. (A Cancel or a network failure throws before this check, and the
                // partial .part is still a valid prefix — keep it, so the next attempt resumes.)
                Files.deleteIfExists(part)
                throw IOException("Checksum mismatch for Nemotron model $modelId: expected $expected, got $actual")
            }
            LOG.info("Nemotron model $modelId verified: size=${Files.size(part)} sha256=$actual")
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally {
            channel.close()
        }
    }

    /**
     * Waits until [channel]'s lock is free, staying responsive to [indicator] the whole time (the
     * holder is another IDE downloading the same model — or a thread of this one; the OS releases
     * the lock when that process exits, so a crashed IDE can never wedge the wait).
     */
    private fun waitWhileLocked(channel: FileChannel, indicator: ProgressIndicator) {
        var announced = false
        while (true) {
            indicator.checkCanceled()
            val acquired = try {
                channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                // Held by another thread of this JVM (the service already serializes per model).
                null
            }
            if (acquired != null) return
            if (!announced) {
                indicator.text = "Waiting for another Voice Prompt download of this model to finish…"
                announced = true
            }
            Thread.sleep(500)
        }
    }

    /**
     * Streams [url] into [part], resuming from whatever [part] already holds. With a non-empty
     * part we send `Range: bytes=N-`; the server's answer decides how to write (review N21):
     * `206` appends, `200` truncates and takes the full body, `416` discards the part and retries
     * fresh. `HttpURLConnection.getInputStream()` throws on a non-2xx answer, so the processor
     * reads the status code first and throws [HttpRequests.HttpStatusException] for a 416.
     */
    private fun downloadInto(part: Path, url: String, indicator: ProgressIndicator, onPercent: ((Int) -> Unit)?) {
        var resumeFrom = if (Files.isRegularFile(part)) Files.size(part) else 0L
        for (attempt in 1..2) {
            val ranged = resumeFrom > 0
            // requestWithRange prepends "bytes=" to the range (platform ConnectionTuner).
            val builder = (if (ranged) HttpRequests.requestWithRange(url, "$resumeFrom-")
            else HttpRequests.request(url))
                .connectTimeout(20_000)
                .readTimeout(60_000)
            try {
                builder.connect { request ->
                    val code = (request.connection as HttpURLConnection).responseCode
                    when (code) {
                        200, 206 -> streamBody(part, request, resumeFrom, code == 206, indicator, onPercent)
                        416 -> throw HttpRequests.HttpStatusException("Range not satisfiable (416)", 416, url)
                        else -> throw IOException("Nemotron model download failed with HTTP $code")
                    }
                }
                return
            } catch (e: HttpRequests.HttpStatusException) {
                if (e.getStatusCode() == 416 && ranged) {
                    LOG.warn("the server rejected the resume range (HTTP 416) on attempt $attempt — " +
                        "discarding the part and re-downloading $url from scratch")
                    Files.deleteIfExists(part)
                    resumeFrom = 0L
                    continue
                }
                throw IOException("Nemotron model download failed with HTTP ${e.getStatusCode()}", e)
            }
        }
        // Unreachable: the second attempt is un-ranged, and 416 only comes in answer to a range.
        throw IOException("Nemotron model download failed: the server rejected every attempt")
    }

    private fun streamBody(
        part: Path,
        request: HttpRequests.Request,
        resumeFrom: Long,
        resuming: Boolean,
        indicator: ProgressIndicator,
        onPercent: ((Int) -> Unit)?,
    ) {
        val connection = request.connection as HttpURLConnection
        val total = if (resuming) {
            // "Content-Range: bytes 100-999/1000" — the whole file is 1000 bytes.
            connection.getHeaderField("Content-Range")
                ?.substringAfterLast('/')?.trim()?.toLongOrNull()
                ?: (resumeFrom + connection.contentLengthLong)
        } else {
            connection.contentLengthLong
        }
        indicator.isIndeterminate = total <= 0
        val options = if (resuming) {
            arrayOf(StandardOpenOption.APPEND)
        } else {
            arrayOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
        }
        request.inputStream.use { input ->
            Files.newOutputStream(part, *options).use { out ->
                val buffer = ByteArray(64 * 1024)
                var read = 0L
                while (true) {
                    indicator.checkCanceled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    read += n
                    if (total > 0) {
                        val done = (resumeFrom + read).coerceAtMost(total)
                        indicator.fraction = done.toDouble() / total
                        onPercent?.invoke((done * 100 / total).toInt())
                    }
                }
            }
        }
    }

    /**
     * Removes `.part` files left behind by a download that died without finishing (review N21). A
     * part is only ever written while its downloader holds the model's download lock, so a part
     * whose lock we can take is stale by definition; one whose lock is held belongs to a live
     * download and is left alone. Only touches the Nemotron `gguf-*.gguf.part` naming.
     */
    internal fun cleanStaleParts(modelsDir: Path, exceptModelId: String? = null) {
        if (!Files.isDirectory(modelsDir)) return
        val removed = mutableListOf<Path>()
        Files.list(modelsDir).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it.startsWith("gguf-") && it.endsWith(".gguf.part") }
                .forEach { name ->
                    val modelId = name.removePrefix("gguf-").removeSuffix(".gguf.part")
                    if (modelId == exceptModelId) return@forEach
                    val part = modelsDir.resolve(name)
                    if (deleteIfUnlocked(part, modelsDir.resolve("gguf-$modelId.gguf.download.lock"))) {
                        removed.add(part)
                        LOG.info("removed a stale Nemotron download part: $name")
                    }
                }
        }
    }

    /**
     * Tries to take [lockFile] for up to two seconds (polling [FileChannel.tryLock]) and deletes
     * [part] when the lock is free. A held lock means a live download owns the part.
     */
    private fun deleteIfUnlocked(part: Path, lockFile: Path): Boolean {
        val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (true) {
                val acquired = try {
                    channel.tryLock()
                } catch (e: OverlappingFileLockException) {
                    null
                }
                if (acquired != null) return Files.deleteIfExists(part)
                if (System.nanoTime() >= deadline) return false
                Thread.sleep(50)
            }
        } finally {
            runCatching { channel.close() }
        }
    }

    /** SHA-256 of a file (hex, lowercase). */
    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}