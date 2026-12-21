package io.github.simoncek.voiceprompt.sink

import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.testFramework.runInEdtAndGet
import com.intellij.ui.content.ContentFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Review N20: findInput runs on every dictation, so its per-call context (the Copilot version,
 * the scanned root, every candidate component) must be debug, not info. The outcome lines
 * (SELECTED / REFUSING / NO input found) stay info — that is the one line a user wants when
 * asking where a dictation went.
 *
 * The tier scan now REFUSES candidates that are not *showing* (the invisible-write fix: a hidden
 * session-card twin must never be written into), and light-test tool-window content is never
 * showing — so the SELECTED path is driven through [LenientChatLocator.findInputIn] with a shown
 * JFrame (the closest thing to a real, on-screen composer a light test can build), while the
 * hidden-card refusal is pinned through the real tool-window entry point, whose content is
 * exactly the visible-but-not-showing shape the gate must reject.
 *
 * Log capture: the platform's test logger is JUL-based (its levels show as FINE/INFO), and JUL
 * loggers are a global registry — so a handler on the root logger catches the records no matter
 * when the platform's logger instances were created.
 */
class LocatorLogLevelTest : LightPlatformTestCase() {

    private val records = CopyOnWriteArrayList<LogRecord>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            records.add(record)
        }

        override fun flush() = Unit

        override fun close() {}
    }
    private val root = Logger.getLogger("")
    private val savedRootLevel = root.level

    override fun setUp() {
        super.setUp()
        // Let debug records through to the handler (the platform may gate them at the logger level).
        root.level = Level.ALL
        Logger.getLogger("io.github.simoncek.voiceprompt").level = Level.ALL
        root.addHandler(handler)
    }

    override fun tearDown() {
        try {
            root.removeHandler(handler)
            Logger.getLogger("io.github.simoncek.voiceprompt").level = savedRootLevel
            root.level = savedRootLevel
        } finally {
            super.tearDown()
        }
    }

    fun test_per_dictation_locator_context_is_debug_and_the_outcome_stays_info() {
        // A shown frame: its children are genuinely `isShowing`, so the tier scan selects one —
        // the outcome a real dictation against a visible composer produces.
        val frame = JFrame("N20 locator fixture")
        val panel = JPanel()
        val field = JTextField()
        panel.add(field)
        runInEdtAndGet {
            frame.contentPane.add(panel)
            frame.pack()
            frame.isVisible = true
        }
        try {
            val input = LenientChatLocator().findInputIn(panel, "fixture frame")
            assertNotNull("a showing editable must be selected, or the test does not exercise findInput", input)

            // Review N20: per-dictation context (the version line, the scanned root, every
            // candidate) is debug — and must not spam the info log on every dictation.
            assertEquals("the Copilot version line must be debug", Level.FINE, levelOf("findInput: copilot="))
            assertEquals("the scanned-root line must be debug", Level.FINE, levelOf("findInput: scanning"))
            assertEquals("the candidate lines must be debug", Level.FINE, levelOf("candidate javax.swing.JTextField"))
            // The outcome stays info — the line a user wants when asking where a dictation went.
            assertEquals("the SELECTED outcome must stay info", Level.INFO, levelOf("findInput: SELECTED"))
        } finally {
            runInEdtAndGet { frame.dispose() }
        }
    }

    fun test_hidden_copilot_card_is_refused_not_selected() {
        // The invisible-write fix: a Copilot-named field that is visible-but-not-showing — a
        // hidden session-card twin — must be REFUSED, never selected. Tool-window content in a
        // light test is exactly that shape (never showing), so the real tool-window entry point
        // pins the refusal end to end.
        val field = CopilotChatInputField()
        val panel = JPanel().apply { add(field) }
        val window = runInEdtAndGet {
            val w = ToolWindowManager.getInstance(project)
                .registerToolWindow("N20 Hidden Copilot Chat", panel, ToolWindowAnchor.BOTTOM)
            // The registered component is not a Content yet — add it, so findInput has a root
            // component to scan (like the real Copilot window, whose content holds the composer).
            w.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "input", false))
            w.setTitle("N20 Hidden Copilot Chat")
            w
        }

        val input = CopilotChatLocator.findInput(window)
        assertNull("a hidden/unmounted card must never be selected", input)

        // The refusal and the "nothing found" outcome are info lines; the context around them stays debug.
        assertEquals(Level.FINE, levelOf("findInput: copilot="))
        assertEquals(Level.FINE, levelOf("scanning tool window"))
        assertEquals("the candidate lines must be debug", Level.FINE, levelOf("candidate "))
        assertEquals("the hidden-card refusal must stay info", Level.INFO, levelOf("findInput: REFUSING"))
        assertEquals("the no-input outcome must stay info", Level.INFO, levelOf("findInput: NO input found"))
    }

    /** The level of the first locator log record carrying [marker], or a failure naming it. */
    private fun levelOf(marker: String): Level =
        records.firstOrNull { it.message?.contains(marker) == true }?.level
            ?: throw AssertionError("no locator log record found for '$marker' — findInput did not run as expected")

    /**
     * A field whose class name carries "copilot" + "input" — the shape the locator's Copilot tier
     * matches, so the refusal path (visible-but-not-showing) is what gets exercised, not the
     * generic fallback.
     */
    private class CopilotChatInputField : JTextField()
}