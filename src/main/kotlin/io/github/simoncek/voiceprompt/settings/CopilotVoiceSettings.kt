package io.github.simoncek.voiceprompt.settings

import io.github.simoncek.voiceprompt.stt.ModelManager
import io.github.simoncek.voiceprompt.stt.NemotronModelManager
import io.github.simoncek.voiceprompt.stt.WhisperLanguage
import io.github.simoncek.voiceprompt.stt.WhisperRuntime
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil
import java.util.concurrent.CopyOnWriteArrayList

@State(name = "CopilotVoiceSettings", storages = [Storage("copilot-voice.xml")])
class CopilotVoiceSettings : PersistentStateComponent<CopilotVoiceSettings.State> {

    class State {
        var autoSend: Boolean = false
        var mode: RecordingMode = RecordingMode.HOLD
        var soundEnabled: Boolean = true
        /** Name of the selected capture device, or null for the system default microphone. */
        var inputDevice: String? = null
        /** Selected Whisper model id (e.g. "base.en"); only used when [engine] = [SttEngine.WHISPER]. */
        var modelName: String = ModelManager.DEFAULT_MODEL
        /** Which STT engine transcribes dictation (§5.1 of the Nemotron plan); Whisper is the default. */
        var engine: SttEngine = SttEngine.WHISPER
        /**
         * Selected Nemotron model id (e.g. "nemotron-q4_k_m"); only used when [engine] =
         * [SttEngine.NEMOTRON]. Kept separate from [modelName] so switching engines never leaves an
         * invalid selection behind — each engine remembers its own model.
         */
        var nemotronModelName: String = NemotronModelManager.DEFAULT_MODEL
        /** How to run inference: Automatic / CPU / GPU. */
        var processingMode: ProcessingMode = ProcessingMode.AUTOMATIC
        /** Language for whisper; "auto" = auto-detect (see WhisperLanguage). */
        var language: String = WhisperLanguage.AUTO.code
        /** CPU threads for whisper; default = half the logical processor count (0 = auto, legacy). */
        var threads: Int = WhisperRuntime.defaultThreads()
        /** The user explicitly deleted the bundled model; its row offers to Restore it from the plugin jar. */
        var bundledModelDeleted: Boolean = false
        /** Show the status bar mic icon while dictation is idle (the widget still shows text while active). */
        var showIdleIndicator: Boolean = true
        /**
         * Review #11, item 4 (opt-in): keep the microphone line open-but-stopped for this many
         * seconds after a stop so the next start is instant. 0 (default) = off.
         */
        var keepMicReadySeconds: Int = 0
    }

    private val state = State()

    var autoSend: Boolean
        get() = state.autoSend
        set(value) {
            state.autoSend = value
        }

    var mode: RecordingMode
        get() = state.mode
        set(value) {
            state.mode = value
        }

    var soundEnabled: Boolean
        get() = state.soundEnabled
        set(value) {
            state.soundEnabled = value
        }

    var inputDevice: String?
        get() = state.inputDevice
        set(value) {
            state.inputDevice = value
        }

    var modelName: String
        get() = state.modelName
        set(value) {
            state.modelName = value
        }

    var engine: SttEngine
        get() = state.engine
        set(value) {
            state.engine = value
        }

    var nemotronModelName: String
        get() = state.nemotronModelName
        set(value) {
            state.nemotronModelName = value
        }

    var processingMode: ProcessingMode
        get() = state.processingMode
        set(value) {
            state.processingMode = value
        }

    var language: String
        get() = state.language
        set(value) {
            state.language = value
        }

    var threads: Int
        get() = state.threads
        set(value) {
            state.threads = value
        }

    var bundledModelDeleted: Boolean
        get() = state.bundledModelDeleted
        set(value) {
            state.bundledModelDeleted = value
        }

    var showIdleIndicator: Boolean
        get() = state.showIdleIndicator
        set(value) {
            state.showIdleIndicator = value
            idleIndicatorListeners.forEach { it() }
        }

    /** Keep the microphone line ready after a stop, in seconds (0 = off). See [State.keepMicReadySeconds]. */
    var keepMicReadySeconds: Int
        get() = state.keepMicReadySeconds
        set(value) {
            state.keepMicReadySeconds = value
        }

    // The status bar widget decides its idle visibility from this setting and re-renders on
    // change. Listeners are invoked on the thread that changes the setting (the settings UI,
    // i.e. the EDT); CopyOnWriteArrayList keeps registration safe from any thread.
    private val idleIndicatorListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addIdleIndicatorListener(listener: () -> Unit) {
        idleIndicatorListeners.add(listener)
    }

    fun removeIdleIndicatorListener(listener: () -> Unit) {
        idleIndicatorListeners.remove(listener)
    }

    override fun getState(): State = state

    override fun loadState(newState: State) {
        XmlSerializerUtil.copyBean(newState, this.state)
    }

    companion object {
        val instance: CopilotVoiceSettings
            get() = ApplicationManager.getApplication().getService(CopilotVoiceSettings::class.java)
    }
}
