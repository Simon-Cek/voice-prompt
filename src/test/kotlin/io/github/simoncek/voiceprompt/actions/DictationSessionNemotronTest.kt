package io.github.simoncek.voiceprompt.actions

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.testFramework.LightPlatformTestCase
import io.github.simoncek.voiceprompt.settings.CopilotVoiceSettings
import io.github.simoncek.voiceprompt.settings.SttEngine
import io.github.simoncek.voiceprompt.stt.ModelManager
import io.github.simoncek.voiceprompt.stt.NemotronModelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase-4 dispatch tests (§5.1 of docs/nemotron-engine-plan.md): [DictationSession.transcribeBody]
 * branches on the Engine setting — Nemotron resolves its own GGUF via [NemotronModelManager] and
 * reaches [io.github.simoncek.voiceprompt.stt.TranscribeCliEngine] through the
 * [DictationSession.nemotronTranscribe] seam, while the whisper path keeps its own seam and the
 * bundled-model fallback. The seams keep these tests free of the ~500 MB model, the CLI binary and
 * a server — the same pattern as [DictationSessionExpectedFailureTest].
 *
 * The settings service is application-level and shared across tests in one JVM, so every setting
 * these tests touch is saved in setUp and restored in tearDown.
 */
class DictationSessionNemotronTest : LightPlatformTestCase() {

    private var savedEngine: SttEngine? = null
    private var savedNemotronModel: String? = null
    private var savedLanguage: String? = null

    override fun setUp() {
        super.setUp()
        val settings = CopilotVoiceSettings.instance
        savedEngine = settings.engine
        savedNemotronModel = settings.nemotronModelName
        savedLanguage = settings.language
    }

    override fun tearDown() {
        try {
            val session = session()
            session.engineTranscribe = null
            session.nemotronTranscribe = null
            session.deliverTranscript = null
            val settings = CopilotVoiceSettings.instance
            savedEngine?.let { settings.engine = it }
            savedNemotronModel?.let { settings.nemotronModelName = it }
            savedLanguage?.let { settings.language = it }
        } finally {
            super.tearDown()
        }
    }

    fun test_nemotron_engine_routes_to_the_cli_seam_with_its_own_model_and_language() {
        val session = session()
        val settings = CopilotVoiceSettings.instance
        settings.engine = SttEngine.NEMOTRON
        settings.nemotronModelName = "nemotron-q4_k_m"
        settings.language = "de"
        prepareNemotronModel("nemotron-q4_k_m")

        val seenModel = AtomicReference<Path?>()
        val seenLanguage = AtomicReference<String?>()
        val delivered = AtomicReference<String?>()
        session.nemotronTranscribe = { _, model, language, _ ->
            seenModel.set(model)
            seenLanguage.set(language)
            "hallo Welt"
        }
        session.deliverTranscript = { _, text -> delivered.set(text) }

        val wav = wavIn("nemotron-1.wav")
        session.transcribeBody(EmptyProgressIndicator(), project, wav, session.claimTranscriptionForTest())

        // The Nemotron branch resolves the GGUF from nemotronModelName — not the whisper modelName.
        assertEquals(NemotronModelManager.modelFile("nemotron-q4_k_m"), seenModel.get())
        // The plugin language code goes through untouched; TranscribeCliEngine maps it to de-DE.
        assertEquals("de", seenLanguage.get())
        assertEquals("hallo Welt", delivered.get())
        assertFalse("the WAV must be cleaned up (review N16)", wav.exists())
    }

    fun test_whisper_engine_ignores_the_nemotron_seam() {
        val session = session()
        val settings = CopilotVoiceSettings.instance
        settings.engine = SttEngine.WHISPER
        prepareWhisperModel()

        val delivered = AtomicReference<String?>()
        session.engineTranscribe = { _, _, _, _ -> "whisper text" }
        session.nemotronTranscribe = { _, _, _, _ ->
            throw AssertionError("the nemotron seam must not run under the whisper engine")
        }
        session.deliverTranscript = { _, text -> delivered.set(text) }

        session.transcribeBody(
            EmptyProgressIndicator(), project, wavIn("whisper-1.wav"), session.claimTranscriptionForTest(),
        )

        // If the whisper branch ever reached the Nemotron seam, the AssertionError would be
        // swallowed into a warn log and `delivered` would stay null — the assert below goes red.
        assertEquals("whisper text", delivered.get())
    }

    fun test_nemotron_without_an_installed_model_does_not_run_the_engine() {
        val session = session()
        val settings = CopilotVoiceSettings.instance
        settings.engine = SttEngine.NEMOTRON
        settings.nemotronModelName = "nemotron-q8_0"
        // Make sure the quant is genuinely absent (no bundled model to fall back to).
        Files.deleteIfExists(NemotronModelManager.modelFile("nemotron-q8_0"))

        val engineRan = AtomicReference(false)
        session.nemotronTranscribe = { _, _, _, _ ->
            engineRan.set(true)
            "x"
        }
        session.deliverTranscript = { _, _ -> }

        val wav = wavIn("nemotron-no-model.wav")
        // The no-model path notifies (with an Open Settings action) and returns; it must not throw
        // and must not reach the engine.
        session.transcribeBody(EmptyProgressIndicator(), project, wav, session.claimTranscriptionForTest())

        assertFalse("the engine must not run without an installed model", engineRan.get())
        assertFalse("the WAV must be cleaned up even on the no-model return (review N16)", wav.exists())
    }

    private fun session(): DictationSession =
        ApplicationManager.getApplication().getService(DictationSession::class.java)

    /** A dummy GGUF at the expected path — resolveActive becomes a fast hit (cf. the whisper tests' prepareModel). */
    private fun prepareNemotronModel(modelId: String) {
        val file = NemotronModelManager.modelFile(modelId).toFile()
        file.parentFile?.mkdirs()
        file.writeText("dummy")
    }

    /** A dummy whisper model at the selected model's path, so the bundled-extraction path is not hit. */
    private fun prepareWhisperModel() {
        val file = ModelManager.modelFile(CopilotVoiceSettings.instance.modelName).toFile()
        file.parentFile?.mkdirs()
        file.writeText("dummy")
    }

    private fun wavIn(name: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "vp-nemotron-${System.nanoTime()}").apply { mkdirs() }
        return File(dir, name).apply { writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46)) }
    }
}