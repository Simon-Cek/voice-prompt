package io.github.simoncek.voiceprompt.sink

import com.github.copilot.agent.session.CopilotAgentSessionManager
import com.intellij.testFramework.LightPlatformTestCase
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import javax.swing.JTextPane

/**
 * The session route resolves Copilot's composer purely reflectively, so the test substitutes the
 * whole chain with stubs carrying the real method names (see [CopilotSessionStubs] and
 * [CopilotAgentSessionManager]) and drives [CopilotSessionRoute.findInput] through the same
 * test-only ClassLoader seam production never uses.
 */
class CopilotSessionRouteTest : LightPlatformTestCase() {

    private val testClassLoader: ClassLoader get() = CopilotSessionRouteTest::class.java.classLoader

    override fun setUp() {
        super.setUp()
        CopilotAgentSessionManager.instance = null
    }

    override fun tearDown() {
        try {
            CopilotAgentSessionManager.instance = null
        } finally {
            super.tearDown()
        }
    }

    fun test_resolves_the_composer_through_the_session_chain() {
        val pane = JTextPane()
        CopilotAgentSessionManager.instance = CopilotAgentSessionManager {
            StubSessionController(StubSessionComponent(StubInputPanel(pane)))
        }

        assertSame(pane, CopilotSessionRoute.findInput(project, testClassLoader))
    }

    fun test_no_open_session_yields_null() {
        // The real manager throws IllegalStateException while no session is open; the route must
        // degrade to null so the caller falls back to the tool-window scan.
        CopilotAgentSessionManager.instance = CopilotAgentSessionManager {
            throw IllegalStateException("currentSessionController has not been initialized yet")
        }

        assertNull(CopilotSessionRoute.findInput(project, testClassLoader))
    }

    fun test_no_manager_instance_yields_null() {
        assertNull(CopilotSessionRoute.findInput(project, testClassLoader))
    }

    fun test_broken_classloader_yields_null() {
        // A classloader without the Copilot classes stands in for "Copilot not installed":
        // the route must swallow ClassNotFoundException and return null, never throw.
        assertNull(CopilotSessionRoute.findInput(project, object : ClassLoader(null) {}))
    }

    fun test_real_lookup_without_copilot_installed_yields_null() {
        // The production entry point resolves the plugin's own classloader; in the test fixture
        // no Copilot plugin is registered, so it must degrade to null instead of throwing.
        assertNull(CopilotSessionRoute.findInput(project))
    }
}