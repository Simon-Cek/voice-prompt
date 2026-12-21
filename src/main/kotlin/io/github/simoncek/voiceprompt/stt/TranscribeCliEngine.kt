package io.github.simoncek.voiceprompt.stt

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * One-shot transcribe.cpp engine (the Nemotron 3.5 ASR path), mirroring [WhisperCliEngine]:
 * same GPU→CPU retry ([GpuHealth]), same timeout/cancel handling, same hallucination blocklist.
 *
 * Differences from the whisper CLI (§3.2/§5.3 of docs/nemotron-engine-plan.md):
 * - the audio file is a POSITIONAL argument, not `-f`;
 * - the language is a BCP-47 locale (`--language en-US`), resolved from the plugin's
 *   [WhisperLanguage] code via [NemotronLanguage] — there is no implicit default;
 * - timestamps are off with `--timestamps none` (replaces `-nt`);
 * - the backend is chosen explicitly with `--backend cpu|vulkan` (replaces `--no-gpu`);
 * - threads use `--threads N` (not `-t`);
 * - there is NO `--suppress-nst` equivalent, so the client-side [HALLUCINATION_PHRASES]
 *   blocklist in [normalizeTranscript] stays as the backstop;
 * - the transcript is read from the `-o <tmpfile>` the CLI writes (clean text, unambiguous),
 *   falling back to the last `text: ` line on stdout. Transcript text is never logged (rule 8).
 */
class TranscribeCliEngine {

    private val log = Logger.getInstance(TranscribeCliEngine::class.java)

    class TranscriptionException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * Transcribes [wavFile] with a one-shot transcribe-cli run. [language] is the plugin's
     * [WhisperLanguage] code (e.g. "en", "auto"); it is mapped to the Nemotron locale here.
     *
     * GPU→CPU retry and the [GpuHealth] blacklist work exactly as in [WhisperCliEngine]
     * (review P3/N9): a non-zero exit with the GPU on retries the utterance once on the CPU;
     * the GPU is blacklisted only when the CPU run CONFIRMS the failure.
     */
    fun transcribe(
        wavFile: File,
        model: Path,
        language: String = WhisperLanguage.AUTO.code,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        useGpu: Boolean = false,
        threads: Int = 0,
        /** The task's indicator: its Cancel button aborts the run and kills the process. Null for unattended calls. */
        indicator: ProgressIndicator? = null,
        /** The processing-settings key scoping the GPU blacklist (see [GpuHealth]); null derives one. */
        processingKey: String? = null,
    ): String {
        val locale = resolveLocale(language)
        val key = processingKey ?: GpuHealth.processingKey(if (useGpu) "GPU" else "CPU", threads)
        val firstGpu = useGpu && !GpuHealth.isBlacklisted(model, key)
        return runOnce(TranscribeRuntime.cliPath(), wavFile, model, locale, timeoutMs, firstGpu, threads, indicator, key)
    }

    /**
     * Test seam for [transcribe]: the same path against an explicit CLI binary, so the GPU→CPU
     * retry tests can drive a fake CLI that fails on the GPU and answers on the CPU. [language]
     * is a plugin code, resolved exactly as in [transcribe].
     */
    internal fun transcribeWithCli(
        cli: Path,
        wavFile: File,
        model: Path,
        language: String,
        timeoutMs: Long,
        useGpu: Boolean,
        threads: Int,
        indicator: ProgressIndicator?,
        processingKey: String? = null,
    ): String {
        val locale = resolveLocale(language)
        val key = processingKey ?: GpuHealth.processingKey(if (useGpu) "GPU" else "CPU", threads)
        val firstGpu = useGpu && !GpuHealth.isBlacklisted(model, key)
        return runOnce(cli, wavFile, model, locale, timeoutMs, firstGpu, threads, indicator, key)
    }

    /** Maps a plugin language code to its Nemotron locale, or fails clearly when there is none. */
    private fun resolveLocale(language: String): String =
        NemotronLanguage.localeFor(language)
            ?: throw TranscriptionException(
                "Language '$language' is not supported by the Nemotron engine " +
                    "(it is adaptation-ready only upstream); pick a supported language or the Whisper engine.",
            )

    /**
     * One transcribe-cli invocation; the GPU→CPU retry lives at its non-zero-exit point.
     * [useGpu] is the BACKEND OF THIS ATTEMPT: a failed GPU attempt retries once on the CPU, and
     * a successful CPU retry confirms the failure as a GPU problem (review N9).
     */
    private fun runOnce(
        cli: Path,
        wavFile: File,
        model: Path,
        locale: String,
        timeoutMs: Long,
        useGpu: Boolean,
        threads: Int,
        indicator: ProgressIndicator?,
        processingKey: String,
    ): String {
        // The CLI writes the clean transcript to -o <file>; a fresh temp file per attempt so the
        // GPU→CPU retry never reads a stale transcript. Deleted in the finally below.
        val outputFile = Files.createTempFile("voice-prompt-transcribe", ".txt")
        try {
            val commandLine = GeneralCommandLine(
                buildArguments(cli, wavFile, model, locale, useGpu, threads, outputFile),
            ).withWorkDirectory(TranscribeRuntime.runtimeDir(cli))
            if (SystemInfo.isLinux || SystemInfo.isMac) {
                commandLine.withEnvironment("LD_LIBRARY_PATH", TranscribeRuntime.runtimeDir(cli))
            }

            val handler = try {
                CapturingProcessHandler(commandLine)
            } catch (t: ExecutionException) {
                log.warn("failed to start transcribe-cli at $cli", t)
                throw TranscriptionException("Could not start transcribe-cli at $cli", t)
            }

            // Track the live handler so DictationSession.dispose() can kill a transcribe-cli that
            // is still running when the IDE shuts down or the plugin is unloaded (review #6).
            activeHandlers += handler
            try {
                val output = if (indicator != null) {
                    handler.runProcessWithProgressIndicator(indicator, timeoutMs.toInt())
                } else {
                    handler.runProcess(timeoutMs.toInt())
                }

                if (output.isTimeout) {
                    throw TranscriptionException("transcribe-cli timed out after ${timeoutMs} ms")
                }
                if (output.isCancelled) {
                    throw TranscriptionException("transcribe-cli was cancelled")
                }
                val exitCode = output.exitCode
                val stderr = output.stderr.trim()
                // Rule 8: never log the transcript. Log the exit code, the backend diagnostic and
                // a stderr snippet (diagnostics/warnings only — the transcript lives in the -o file
                // and the stdout `text:` line, neither of which is logged here).
                val backend = output.stdout.lineSequence()
                    .firstOrNull { it.trimStart().startsWith("backend:") }?.trim()
                log.info("transcribe-cli exit=$exitCode ${backend.orEmpty()} stderr='${stderr.take(300)}'")
                if (exitCode != 0) {
                    if (useGpu) {
                        // Review P3: the GPU run failed (weak iGPU / flaky driver); the CPU run of
                        // the same utterance may still work. One retry, then a combined error below.
                        // Review N9 #1: the retry CONFIRMS the failure — the GPU is blacklisted only
                        // if the CPU run succeeds. If the CPU fails too, it is not a GPU problem.
                        log.warn("transcribe-cli exited $exitCode on the GPU; retrying once with --backend cpu")
                        return try {
                            val text = runOnce(cli, wavFile, model, locale, timeoutMs, false, threads, indicator, processingKey)
                            if (GpuHealth.noteFailure(model, processingKey)) notifyGpuBlacklisted(model)
                            text
                        } catch (cpuFailure: TranscriptionException) {
                            log.warn("transcribe-cli also exited non-zero on the CPU (${cpuFailure.message}); no GPU blacklist")
                            throw TranscriptionException(
                                "transcribe-cli failed on the GPU (exit $exitCode) and again on the CPU: ${cpuFailure.message}",
                                cpuFailure,
                            )
                        }
                    }
                    val detail = stderr.lineSequence().toList().takeLast(5).joinToString(" | ")
                    throw TranscriptionException("transcribe-cli exited with code $exitCode${if (detail.isNotEmpty()) ": $detail" else ""}")
                }
                return normalizeTranscript(readTranscript(outputFile, output.stdout))
            } finally {
                activeHandlers -= handler
            }
        } finally {
            Files.deleteIfExists(outputFile)
        }
    }

    /**
     * Reads the transcript: the `-o` file the CLI wrote (clean text, no diagnostics, newlines
     * intact) is authoritative; a missing/empty file falls back to the last `text: ` line on
     * stdout. The file is deleted by the caller's finally block.
     */
    internal fun readTranscript(outputFile: Path, stdout: String): String {
        val fromFile = runCatching { Files.readString(outputFile) }.getOrNull()
        if (!fromFile.isNullOrBlank()) return fromFile
        return stdout.lineSequence()
            .lastOrNull { it.startsWith(TEXT_LINE_PREFIX) }
            ?.removePrefix(TEXT_LINE_PREFIX)
            ?.trim()
            .orEmpty()
    }

    /**
     * Post-processes the transcript: collapse whitespace and drop transcripts made up entirely of
     * known non-speech hallucinations. transcribe.cpp has no `--suppress-nst` equivalent, so this
     * blocklist (the same one [WhisperCliEngine] uses) is the backstop. Nemotron's native PnC +
     * RNN-T makes NST-style hallucinations less likely, but the backstop stays. Only a transcript
     * made up *entirely* of such phrases is dropped — "Thank you for the help" must survive.
     */
    internal fun normalizeTranscript(raw: String): String {
        val text = raw.lineSequence()
            .map { line -> line.replace(MULTIPLE_SPACES, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return if (isHallucination(text)) "" else text
    }

    /** True when every line of [text] is a known non-speech hallucination. */
    private fun isHallucination(text: String): Boolean {
        val lines = text.lineSequence()
            .map { it.trim().trimEnd('.', '!', '?', ' ').lowercase().trim() }
            .filter { it.isNotEmpty() }
            .toList()
        return lines.isNotEmpty() && lines.all { it in HALLUCINATION_PHRASES }
    }

    fun buildArguments(
        cli: Path,
        wavFile: File,
        model: Path,
        locale: String,
        useGpu: Boolean = false,
        threads: Int = 0,
        outputFile: Path,
    ): List<String> {
        val base = listOf(
            cli.toString(),
            "-m", model.toString(),
            // Nemotron needs an explicit language (no implicit default); `auto` is detection mode.
            "--language", locale,
            // Replace whisper's -nt: no timestamps in the transcript.
            "--timestamps", "none",
            // The clean transcript goes to this file (parsed by readTranscript), not stdout.
            "-o", outputFile.toString(),
        )
        // transcribe.cpp defaults to a conservative thread count; pass --threads only when resolved.
        val withThreads = if (threads > 0) base + listOf("--threads", threads.toString()) else base
        // Choose the backend explicitly: vulkan when the GPU is requested, cpu otherwise.
        val backend = if (useGpu) "vulkan" else "cpu"
        // The audio file is a positional argument (last), not -f.
        return withThreads + listOf("--backend", backend, wavFile.absolutePath)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 120_000L
        private const val TEXT_LINE_PREFIX = "text: "
        private val MULTIPLE_SPACES = Regex(" {2,}")

        /**
         * Non-speech output backstop (mirrors [WhisperCliEngine]'s blocklist): short filler
         * phrases and non-speech tags that slip through on silence/noise. Compared
         * case-insensitively, with trailing punctuation stripped, against each whole line.
         * Deliberately short: one-word replies like "ok" are legit dictation and must survive.
         */
        private val HALLUCINATION_PHRASES = setOf(
            "(music)", "[music]",
            "(singing)", "[singing]",
            "(applause)", "[applause]",
            "(laughter)", "[laughter]",
            "(silence)", "[silence]",
            "(speech noise)", "[speech noise]",
            "thank you", "you",
        )

        /** transcribe-cli handlers that are running right now (concurrent: more than one may transcribe). */
        private val activeHandlers: MutableSet<CapturingProcessHandler> =
            Collections.newSetFromMap(ConcurrentHashMap())

        /**
         * Kills every transcribe-cli process still running. Called from
         * [io.github.simoncek.voiceprompt.actions.DictationSession] on dispose (IDE shutdown,
         * dynamic plugin unload) so no inference process outlives the plugin (review #6). Safe to
         * call when nothing is running.
         */
        fun killActiveProcesses() {
            for (handler in activeHandlers) {
                runCatching { handler.destroyProcess() }
            }
            activeHandlers.clear()
        }
    }
}