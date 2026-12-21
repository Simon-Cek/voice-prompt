package com.github.copilot.agent.session

import com.intellij.openapi.project.Project

/**
 * TEST DOUBLE for Copilot's `CopilotAgentSessionManager` — same fully-qualified name and the same
 * reflective shape as the real plugin class (a static `Companion` field carrying
 * `getInstance(Project)`, plus `getCurrentSessionController()` which throws while no session is
 * open), so [io.github.simoncek.voiceprompt.sink.CopilotSessionRoute] can be exercised without
 * the plugin. Verified against Copilot 1.19.0-252 and 1.22.0-261, where both shapes are identical.
 *
 * The real class ships in the Copilot plugin jar — a sandbox-only dependency that is not part of
 * the plugin artifact. This stub shadows it on the test classpath; nothing else in the test
 * sources touches the real class. Production code never loads either: the session route resolves
 * the class by name through the Copilot plugin's own classloader, which contains no test fixtures.
 */
class CopilotAgentSessionManager(
    private val controllerProvider: () -> Any,
) {

    /** Mirrors the real method name and its "no session open" failure mode (an IllegalStateException). */
    fun getCurrentSessionController(): Any = controllerProvider()

    companion object {
        /** Set by the test; the reflective route reaches the manager through getInstance. */
        @Volatile
        var instance: CopilotAgentSessionManager? = null

        /**
         * Mirrors the real `Companion.getInstance(Project)`: a static `Companion` field plus an
         * instance method on it — exactly the shape the reflective route resolves.
         */
        fun getInstance(project: Project): CopilotAgentSessionManager =
            instance ?: throw IllegalStateException("stub: no manager instance registered")
    }
}