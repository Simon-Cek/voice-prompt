package io.github.simoncek.voiceprompt.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Unit tests for [TranscribeCliEngine]'s pure logic: argument build (§5.3 of the Nemotron plan),
 * `-o`/stdout transcript parsing, the hallucination blocklist, and the unsupported-language guard.
 * The GPU→CPU retry / blacklist lives in [TranscribeCliGpuBlacklistTest] (fake CLI).
 */
class TranscribeCliEngineTest {

    private val cli: Path = Paths.get("/opt/voice-prompt/runtime/v0.6.0/linux-x64/transcribe-cli")
    private val model: Path = Paths.get("/home/user/.voice-prompt/models/gguf-nemotron-q4_k_m.gguf")
    private val wav: File = File("/tmp/recording.wav")
    private val outFile: Path = Paths.get("/tmp/transcript-out.txt")

    private fun args(
        locale: String = "en-US",
        useGpu: Boolean = false,
        threads: Int = 0,
    ): List<String> = TranscribeCliEngine().buildArguments(cli, wav, model, locale, useGpu, threads, outFile)

    @Test
    fun `builds the transcribe-cli arguments on the cpu`() {
        // Expectations derive from the same objects handed to buildArguments (the engine
        // stringifies them via toString()/absolutePath), so they hold on every platform —
        // hardcoded "/tmp/..." strings fail on Windows, where they become C:\tmp\....
        assertEquals(
            listOf(
                cli.toString(),
                "-m", model.toString(),
                "--language", "en-US",
                "--timestamps", "none",
                "-o", outFile.toString(),
                "--backend", "cpu",
                wav.absolutePath,
            ),
            args(),
        )
    }

    @Test
    fun `passes the vulkan backend when the gpu is requested`() {
        val a = args(useGpu = true)
        assertEquals("vulkan", a[a.indexOf("--backend") + 1])
        assertFalse("cpu must not be forced when the gpu is requested", a.contains("--backend cpu"))
    }

    @Test
    fun `passes the requested locale verbatim`() {
        assertEquals("de-DE", args(locale = "de-DE")[args(locale = "de-DE").indexOf("--language") + 1])
        assertEquals("auto", args(locale = "auto")[args(locale = "auto").indexOf("--language") + 1])
    }

    @Test
    fun `passes the resolved thread count with --threads`() {
        val a = args(threads = 8)
        assertEquals("8", a[a.indexOf("--threads") + 1])
    }

    @Test
    fun `omits --threads when no thread count is set`() {
        assertFalse(args(threads = 0).contains("--threads"))
    }

    @Test
    fun `the audio file is the trailing positional argument`() {
        val a = args()
        assertEquals(wav.absolutePath, a.last())
        assertFalse("the audio must not be passed with -f (that is whisper-cli)", a.contains("-f"))
    }

    @Test
    fun `never passes the whisper-only flags`() {
        val a = args()
        assertFalse(a.contains("--suppress-nst"))
        assertFalse(a.contains("-nt"))
        assertFalse(a.contains("--no-gpu"))
        assertFalse(a.contains("-l"))
    }

    // ---- transcript parsing (§5.3: parse the -o file, fall back to the stdout text: line) ----

    @Test
    fun `reads the transcript from the -o file when present`() {
        val dir = Files.createTempDirectory("vp-asr-parse")
        dir.toFile().deleteOnExit()
        val out = dir.resolve("t.txt")
        Files.writeString(out, "However, due to the slow channels.\n")
        val stdout = "backend: CPU\ntext: SHOULD NOT BE USED\nrun: ok\n"
        assertEquals("However, due to the slow channels.\n", TranscribeCliEngine().readTranscript(out, stdout))
    }

    @Test
    fun `falls back to the last text line on stdout when the -o file is empty`() {
        val dir = Files.createTempDirectory("vp-asr-parse")
        dir.toFile().deleteOnExit()
        val out = dir.resolve("missing.txt") // never written by the CLI
        val stdout = "backend: CPU\ntext: first line\ntext: the real transcript\nrun: ok\n"
        assertEquals("the real transcript", TranscribeCliEngine().readTranscript(out, stdout))
    }

    @Test
    fun `returns empty when there is neither a file nor a text line`() {
        val dir = Files.createTempDirectory("vp-asr-parse")
        dir.toFile().deleteOnExit()
        val out = dir.resolve("empty.txt")
        Files.writeString(out, "   \n") // blank file
        assertEquals("", TranscribeCliEngine().readTranscript(out, "backend: CPU\nrun: ok\n"))
    }

    // ---- hallucination blocklist (the --suppress-nst backstop) ----

    @Test
    fun `drops a transcript that is entirely a known hallucination`() {
        assertEquals("", TranscribeCliEngine().normalizeTranscript("(music)"))
        assertEquals("", TranscribeCliEngine().normalizeTranscript("Thank you."))
        assertEquals("", TranscribeCliEngine().normalizeTranscript("thank you\nyou"))
    }

    @Test
    fun `keeps real dictation that merely contains a blocked phrase`() {
        assertEquals("Thank you for the help", TranscribeCliEngine().normalizeTranscript("Thank you for the help"))
        assertEquals("ok", TranscribeCliEngine().normalizeTranscript("ok"))
    }

    @Test
    fun `collapses whitespace and drops blank lines`() {
        assertEquals("hello world", TranscribeCliEngine().normalizeTranscript("hello   world"))
        assertEquals("one\ntwo", TranscribeCliEngine().normalizeTranscript("one\n\n\ntwo\n"))
    }

    // ---- unsupported-language guard (Greek / Thai are adaptation-ready only) ----

    @Test
    fun `an unsupported language fails clearly before any process is started`() {
        // resolveLocale runs before TranscribeRuntime.cliPath(), so no runtime extraction happens.
        try {
            TranscribeCliEngine().transcribe(wav, model, language = "el")
            error("expected an unsupported language to throw")
        } catch (t: TranscribeCliEngine.TranscriptionException) {
            assertTrue("the message must name the language: ${t.message}", t.message!!.contains("el"))
        }
        try {
            TranscribeCliEngine().transcribe(wav, model, language = "th")
            error("expected an unsupported language to throw")
        } catch (t: TranscribeCliEngine.TranscriptionException) {
            assertTrue(t.message!!.contains("th"))
        }
    }

    @Test
    fun `a supported language does not throw the unsupported guard`() {
        // "en" resolves to en-US; we do not run the CLI here, only that resolveLocale accepts it.
        // (transcribeWithCli with a nonexistent CLI would fail at process start, not at resolveLocale.)
        assertEquals("en-US", NemotronLanguage.localeFor("en"))
    }
}

/** The §5.5 plugin-language → Nemotron-locale mapping, verified against the NVIDIA model card. */
class NemotronLanguageTest {

    @Test
    fun `maps auto to auto`() {
        assertEquals("auto", NemotronLanguage.localeFor("auto"))
        assertTrue(NemotronLanguage.isSupported("auto"))
    }

    @Test
    fun `maps the transcription-ready and broad-coverage languages`() {
        val expected = mapOf(
            "en" to "en-US", "es" to "es-ES", "de" to "de-DE", "fr" to "fr-FR", "it" to "it-IT",
            "pt" to "pt-BR", "nl" to "nl-NL", "ru" to "ru-RU", "tr" to "tr-TR", "ar" to "ar-AR",
            "hi" to "hi-IN", "ja" to "ja-JP", "ko" to "ko-KR", "vi" to "vi-VN", // transcription-ready
            "sv" to "sv-SE", "no" to "nb-NO", "da" to "da-DK", "fi" to "fi-FI", "pl" to "pl-PL",
            "cs" to "cs-CZ", "hu" to "hu-HU", "ro" to "ro-RO", "zh" to "zh-CN", // broad-coverage
        )
        for ((code, locale) in expected) {
            assertEquals("language $code", locale, NemotronLanguage.localeFor(code))
            assertTrue("language $code must be supported", NemotronLanguage.isSupported(code))
        }
        assertEquals(23, expected.size)
    }

    @Test
    fun `greek and thai are adaptation-ready only and map to null`() {
        assertNull(NemotronLanguage.localeFor("el"))
        assertNull(NemotronLanguage.localeFor("th"))
        assertFalse(NemotronLanguage.isSupported("el"))
        assertFalse(NemotronLanguage.isSupported("th"))
    }

    @Test
    fun `an unknown code maps to null and is unsupported`() {
        assertNull(NemotronLanguage.localeFor("xx"))
        assertFalse(NemotronLanguage.isSupported("xx"))
    }

    @Test
    fun `every plugin language is either mapped or explicitly unsupported`() {
        // No WhisperLanguage may fall through the mapping unexamined: each is either a production
        // locale or one of the two adaptation-ready exceptions (el, th).
        val unsupported = setOf("el", "th")
        for (lang in WhisperLanguage.values()) {
            val locale = NemotronLanguage.localeFor(lang.code)
            if (lang.code in unsupported) {
                assertNull("${lang.name} must be unsupported", locale)
            } else {
                assertTrue("${lang.name} (${lang.code}) must map to a locale", locale != null)
            }
        }
    }
}