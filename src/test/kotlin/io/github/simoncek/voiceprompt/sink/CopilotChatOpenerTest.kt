package io.github.simoncek.voiceprompt.sink

import com.github.copilot.chat.window.CopilotChatToolWindowController
import com.intellij.testFramework.LightPlatformTestCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue

/**
 * The chat opener resolves Copilot's controller purely reflectively, so the test substitutes the
 * whole chain with a stub carrying the real method names (see [CopilotChatToolWindowController])
 * and drives [CopilotChatOpener.showChatToolWindow] through the same test-only ClassLoader seam
 * production never uses. Mirrors [CopilotSessionRouteTest].
 */
class CopilotChatOpenerTest : LightPlatformTestCase() {

    private val testClassLoader: ClassLoader get() = CopilotChatOpenerTest::class.java.classLoader

    override fun setUp() {
        super.setUp()
        CopilotChatToolWindowController.instance = null
        CopilotChatToolWindowController.lastRequestedProject = null
    }

    override fun tearDown() {
        try {
            CopilotChatToolWindowController.instance = null
            CopilotChatToolWindowController.lastRequestedProject = null
        } finally {
            super.tearDown()
        }
    }

    fun test_asks_the_controller_to_show_the_window() {
        val controller = CopilotChatToolWindowController(project)
        CopilotChatToolWindowController.instance = controller

        assertTrue(CopilotChatOpener.showChatToolWindow(project, testClassLoader))
        assertEquals(1, controller.showCalls)
        assertSame(project, CopilotChatToolWindowController.lastRequestedProject)
    }

    fun test_no_controller_instance_yields_false() {
        // The real getInstance throws while no controller is registered; the opener must degrade
        // to false so the caller falls back to the balloon.
        assertFalse(CopilotChatOpener.showChatToolWindow(project, testClassLoader))
    }

    fun test_broken_classloader_yields_false() {
        // A classloader without the Copilot classes stands in for "Copilot not installed": the
        // opener must swallow ClassNotFoundException and return false, never throw.
        assertFalse(CopilotChatOpener.showChatToolWindow(project, object : ClassLoader(null) {}))
    }

    fun test_real_lookup_without_copilot_installed_yields_false() {
        // The production entry point resolves the plugin's own classloader; in the test fixture no
        // Copilot plugin is registered, so it must degrade to false instead of throwing.
        assertFalse(CopilotChatOpener.showChatToolWindow(project))
    }
}