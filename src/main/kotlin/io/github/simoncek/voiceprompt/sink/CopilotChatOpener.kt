package io.github.simoncek.voiceprompt.sink

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project

/**
 * Asks Copilot itself to show its chat tool window — the step between "no chat window found" and
 * the balloon, for a chat the user closed or one never opened in the current IDE session.
 *
 * Why this exists: a fresh IDE registers no "GitHub Copilot Chat" tool window until it is opened
 * the first time (verified against Copilot 1.19.0-252: a dictation right after startup found no
 * tool window at all, and Copilot's controller only initialized once the chat was shown), so the
 * platform's [com.intellij.openapi.wm.ToolWindowManager] has nothing to show. Copilot's own
 * controller exposes exactly the operation needed — `showToolWindow()` — and the platform's
 * `ShowCopilotChatToolWindowListener` drives the same path when the user opens the chat.
 *
 * Reflective, like [CopilotSessionRoute]: the controller is Copilot-internal and this plugin does
 * not compile against Copilot. The chain was verified against Copilot 1.19.0-252:
 *
 * ```text
 * CopilotChatToolWindowController.getInstance(project)   // static bridge on the class
 *     .showToolWindow()
 * ```
 *
 * Any failure — Copilot not installed, no controller yet, a future Copilot that renamed something
 * — yields false, and the caller falls back to the balloon. The route can only improve delivery;
 * it cannot make a working fallback worse.
 */
object CopilotChatOpener {

    private val log = Logger.getInstance(CopilotChatOpener::class.java)

    private const val CONTROLLER_CLASS = "com.github.copilot.chat.window.CopilotChatToolWindowController"

    /**
     * Requests that [project]'s Copilot chat tool window be shown. Returns whether the request
     * was made — not whether the window appeared: a cold open builds its content asynchronously
     * (and with no prior registration the registration itself appears only once Copilot creates
     * the window), so the caller polls for the composer afterwards (see `SwingInjectionSink`).
     * Never throws.
     */
    fun showChatToolWindow(project: Project): Boolean = showChatToolWindow(project, copilotPluginClassLoader())

    /**
     * [classLoader] is the test seam: it substitutes the Copilot plugin's classloader (test stubs
     * mirror the reflection shape). Production always passes [copilotPluginClassLoader].
     */
    internal fun showChatToolWindow(project: Project, classLoader: ClassLoader?): Boolean {
        if (classLoader == null) {
            log.debug("chat opener: Copilot plugin not loaded; skipping")
            return false
        }
        return try {
            val controllerClass = Class.forName(CONTROLLER_CLASS, false, classLoader)
            val controller = invokeGetInstance(controllerClass, project) ?: error("controller instance is null")
            controller.javaClass.getMethod("showToolWindow").invoke(controller)
            log.info("chat opener: asked Copilot's controller to show the chat tool window")
            true
        } catch (t: Throwable) {
            log.debug("chat opener: unavailable (${t.javaClass.simpleName}: ${t.message})")
            false
        }
    }

    /**
     * `getInstance(Project)` resolves as a static bridge on the class (`@JvmStatic`) or as an
     * instance method on the companion, depending on how the host compiled it — try both, the
     * same way [CopilotSessionRoute] reaches the session manager.
     */
    private fun invokeGetInstance(controllerClass: Class<*>, project: Project): Any? {
        val static = runCatching {
            controllerClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        }.getOrNull()
        if (static != null) return static
        return runCatching {
            val companion = controllerClass.getField("Companion").get(null)
            companion.javaClass.getMethod("getInstance", Project::class.java).invoke(companion, project)
        }.getOrNull()
    }
}