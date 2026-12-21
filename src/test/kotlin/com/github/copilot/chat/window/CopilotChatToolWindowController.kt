package com.github.copilot.chat.window

import com.intellij.openapi.project.Project

/**
 * TEST DOUBLE for Copilot's `CopilotChatToolWindowController` — same fully-qualified name and the
 * same reflective shape as the real plugin class (a static `getInstance(Project)` bridge on the
 * class, plus `showToolWindow()`), so
 * [io.github.simoncek.voiceprompt.sink.CopilotChatOpener] can be exercised without the plugin.
 * Verified against Copilot 1.19.0-252.
 *
 * The real class ships in the Copilot plugin jar — a sandbox-only dependency that is not part of
 * the plugin artifact. This stub shadows it on the test classpath; nothing else in the test
 * sources touches the real class. Production code never loads either: the opener resolves the
 * class by name through the Copilot plugin's own classloader, which contains no test fixtures.
 */
class CopilotChatToolWindowController(
    val hostedProject: Project,
) {

    /** How often `showToolWindow()` was called — what the test asserts on. */
    var showCalls: Int = 0
        private set

    /** Mirrors the real method name: shows (or re-shows) the chat tool window. */
    fun showToolWindow() {
        showCalls++
    }

    companion object {
        /** Set by the test; the reflective route reaches the controller through getInstance. */
        @Volatile
        var instance: CopilotChatToolWindowController? = null

        /** The last project handed to getInstance — pins that the opener passes the right one. */
        @Volatile
        var lastRequestedProject: Project? = null

        /**
         * Mirrors the real `@JvmStatic` `getInstance(Project)`: a static bridge on the class —
         * exactly the shape the reflective route resolves first — delegating to the instance the
         * test registered.
         */
        @JvmStatic
        fun getInstance(project: Project): CopilotChatToolWindowController {
            lastRequestedProject = project
            return instance ?: throw IllegalStateException("stub: no controller instance registered")
        }
    }
}