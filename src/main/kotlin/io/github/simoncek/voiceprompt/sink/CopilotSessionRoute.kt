package io.github.simoncek.voiceprompt.sink

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import javax.swing.text.JTextComponent

/**
 * Locates Copilot's live chat composer through the plugin's own session API, reflectively — the
 * same route Copilot's own "prefill the input" feature uses internally.
 *
 * Why this route exists: since Copilot 1.22 the chat can be hosted in the platform's Agent Threads
 * tool window or in an editor tab, so scanning the "GitHub Copilot Chat" tool window (the job of
 * [CopilotChatLocator]) finds only hidden session-card twins — dictations used to land in a
 * component nobody could see. Asking the session manager for the *current* session's input area is
 * host-agnostic: it returns the live composer wherever it lives.
 *
 * The plugin does not compile against Copilot (it is a sandbox-only dependency), so every hop is
 * reflective. The chain below was verified against Copilot 1.19.0-252 and 1.22.0-261 — identical
 * signatures in both:
 *
 * ```text
 * CopilotAgentSessionManager.Companion.getInstance(project)  // public static Companion field
 *     .getCurrentSessionController()   // throws IllegalStateException while no session is open
 *     .getComponent()                  // CopilotAgentSessionComponent
 *     .getInputPanel()                 // CopilotAgentInputPanel(Base)
 *     .getTextInputArea()              // CopilotAgentInputTextArea, a JTextPane
 * ```
 *
 * Every hop is wrapped: any failure (Copilot not installed, no session open, a future Copilot that
 * renamed something) yields null, and the caller falls back to the tool-window scan. The route can
 * only improve delivery — it cannot make a working fallback worse.
 */
object CopilotSessionRoute {

    private val log = Logger.getInstance(CopilotSessionRoute::class.java)

    private const val MANAGER_CLASS = "com.github.copilot.agent.session.CopilotAgentSessionManager"

    /**
     * The live composer of [project]'s current Copilot session, or null when there is no session,
     * Copilot is not installed, or the session API does not look like the chain above. Never
     * throws: every failure mode degrades to null so the caller can fall back.
     */
    fun findInput(project: Project): JTextComponent? = findInput(project, copilotPluginClassLoader())

    /**
     * [classLoader] is the test seam: it substitutes the Copilot plugin's classloader (test stubs
     * mirror the reflection shape). Production always passes [copilotPluginClassLoader].
     */
    internal fun findInput(project: Project, classLoader: ClassLoader?): JTextComponent? {
        if (classLoader == null) {
            log.debug("session route: Copilot plugin not loaded; skipping")
            return null
        }
        return try {
            val managerClass = Class.forName(MANAGER_CLASS, false, classLoader)
            val companion = managerClass.getField("Companion").get(null)
            val manager = companion.javaClass.getMethod("getInstance", Project::class.java).invoke(companion, project)
                ?: error("CopilotAgentSessionManager.getInstance returned null")
            val controller = manager.javaClass.getMethod("getCurrentSessionController").invoke(manager)
                ?: error("no current session controller")
            val component = controller.javaClass.getMethod("getComponent").invoke(controller)
                ?: error("session component has no component")
            val panel = component.javaClass.getMethod("getInputPanel").invoke(component)
                ?: error("session component has no input panel")
            val input = panel.javaClass.getMethod("getTextInputArea").invoke(panel) as? JTextComponent
            if (input == null) {
                log.debug("session route: chain resolved but the input area is not a JTextComponent")
            } else {
                // "found", not "selected": the caller decides whether this component is actually
                // on screen (a CardLayout session card that is not the mounted one is not showing).
                log.info("session route: FOUND ${input.javaClass.name} via Copilot's session API")
            }
            input
        } catch (t: Throwable) {
            // The common case is IllegalStateException "currentSessionController has not been
            // initialized yet" — no session is open, which is normal. Older Copilot versions and
            // future renames land here too. All of them just mean: fall back to the window scan.
            log.debug("session route: unavailable (${t.javaClass.simpleName}: ${t.message})")
            null
        }
    }
}

/**
 * The Copilot plugin's classloader, or null when the plugin is not installed/loaded. Shared by
 * every reflective route into Copilot ([CopilotSessionRoute], [CopilotChatOpener]).
 *
 * Intentionally reflective, exactly like [CopilotVersion.lookup]: the static
 * `PluginManager.getPlugin` / `PluginManagerCore.getPlugin` facades are `@ApiStatus.Internal`
 * from platform 262 on (they fail the Plugin Verifier build), and `PluginId.getId` is only a
 * plain static method up to 251 — reflecting the long-stable facade keeps this binary-
 * compatible across 242..263 and the verifier clean. `getPluginClassLoader` is resolved on the
 * descriptor's runtime class, so it works whether the interface or the impl declares it.
 */
internal fun copilotPluginClassLoader(): ClassLoader? = try {
    val pluginIdClass = Class.forName("com.intellij.openapi.extensions.PluginId")
    val pluginId = pluginIdClass.getMethod("getId", String::class.java).invoke(null, COPILOT_PLUGIN_ID)
    val descriptor = Class.forName("com.intellij.ide.plugins.PluginManager")
        .getMethod("getPlugin", pluginIdClass)
        .invoke(null, pluginId)
    descriptor?.javaClass?.getMethod("getPluginClassLoader")?.invoke(descriptor) as? ClassLoader
} catch (t: Throwable) {
    classLoaderLog.debug("cannot resolve the Copilot classloader (${t.javaClass.simpleName})")
    null
}

private const val COPILOT_PLUGIN_ID = "com.github.copilot"

private val classLoaderLog: Logger = Logger.getInstance("io.github.simoncek.voiceprompt.sink.CopilotPluginClassLoader")