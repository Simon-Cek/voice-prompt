package io.github.simoncek.voiceprompt.sink

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.EditorTextField
import java.awt.Component
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.JTextComponent

/**
 * Primary strategy: locate the chat input component and write the transcript into it directly — no
 * clipboard side effects. Works for both Swing text fields and IntelliJ editor-backed inputs.
 *
 * Two routes locate the input, in order:
 * 1. [CopilotSessionRoute] — Copilot's own session API, via reflection. Host-agnostic: it finds
 *    the live composer whether the chat lives in the "GitHub Copilot Chat" tool window, the
 *    platform's Agent Threads window, or an editor tab (the Copilot 1.22 layouts, where a window
 *    scan only finds hidden session-card twins).
 * 2. [CopilotChatLocator] — the classic tool-window scan, the fallback for older Copilot versions
 *    and for anything the session route cannot resolve.
 */
class SwingInjectionSink : ChatSink {

    private val log = Logger.getInstance(SwingInjectionSink::class.java)

    override fun isAvailable(project: Project?): Boolean {
        // No longer gated on finding a tool window: since Copilot 1.22 the chat can live in the
        // platform's Agent Threads window or an editor tab, where the window scan finds nothing —
        // but the session route can still deliver. When neither route finds an input, insert()
        // reports failure and the chain moves on to the next sink, exactly as before.
        return project != null && !project.isDisposed
    }

    override fun insert(
        project: Project?,
        text: String,
        autoSend: Boolean,
        isCancelled: () -> Boolean,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val p = project ?: return onComplete(Result.failure(NoCopilotWindowException()))

        // Preferred route (Copilot 1.22+): Copilot's own session API. Any failure — Copilot not
        // installed, no open session, renamed internals — returns null and falls through to the
        // window scan, so older Copilot versions keep working exactly as before.
        val sessionInput = CopilotSessionRoute.findInput(p)
        if (sessionInput != null) {
            // The session API answers with the *current session controller's* composer — which is
            // not necessarily the one on screen: the manager keeps every session's component as a
            // CardLayout card and only the active card is mounted (Copilot 1.22's
            // AbstractSessionManager.showContent). Inserting into an unmounted card grows its
            // document silently while the user stares at an empty, visible composer — the exact
            // "insert succeeded, nothing appears" failure this gate exists for. Log the found
            // component's visibility first: when the report comes back "not showing", the log says
            // so explicitly instead of leaving "insert succeeded" as the only clue.
            log.info("insert: session-route input ${describe(sessionInput)}")
            if (sessionInput.isShowing) {
                // Show the hosting tool window when there is one and it is hidden, so the transcript
                // lands where the user can see it and the auto-send Enter reaches a focused composer —
                // the same behaviour the window-scan path always had (it called window.show() first).
                // Best-effort: an editor-tab-hosted chat has no tool window, and a failed lookup must
                // never block delivery.
                val host = findHostWindow(p, sessionInput)
                if (host != null && !host.isVisible) {
                    log.info("insert: showing the hidden host tool window '${host.title}' for the session input")
                    host.show { commit(p, sessionInput, text, autoSend, isCancelled, onComplete) }
                } else {
                    commit(p, sessionInput, text, autoSend, isCancelled, onComplete)
                }
                return
            }
            // Not on screen: a detached/unmounted twin. Never insert into it — fall through to the
            // visible-UI scan below instead of growing an invisible document.
            log.warn("insert: session-route input is NOT showing — refusing to write into a hidden component")
        }

        // The session route found nothing (or something invisible): scan the *visible* window
        // hierarchy for Copilot's chat input. This is the host-agnostic sibling of the tool-window
        // scan below — it also covers editor-tab-hosted chats, which no tool-window scan can see.
        // Since Copilot 1.22 the composer can be an editor-backed ChatInputEditor (a
        // TextFieldWithCompletion/EditorTextField, NOT a JTextComponent), so the scan looks for
        // both kinds of input widget.
        val visible = findVisibleCopilotInput()
        if (visible != null) {
            log.info("insert: using the visible-UI scan hit instead of the session route")
            onComplete(inject(p, visible, text, autoSend, isCancelled))
            return
        }

        // Fallback: the classic tool-window scan (pre-1.22 layouts, and any Copilot whose session
        // API cannot be reflected into).
        val window = CopilotChatLocator.findToolWindow(p)
        if (window != null) {
            // Copilot can create its composer lazily, after the tool window has been shown (review #7):
            // search inside the "window is shown" callback, and poll if the content is still under
            // construction — the very first dictation with a closed chat used to find nothing. The
            // settlement token is checked on every deferred round (review N19).
            val content = window.contentManager.contents.firstOrNull()
            when {
                content == null -> window.show { awaitInput(p, window, text, autoSend, isCancelled, onComplete, OPEN_POLL_DEADLINE_MS) }
                content.component == null -> window.activate { awaitInput(p, window, text, autoSend, isCancelled, onComplete, OPEN_POLL_DEADLINE_MS) }
                else -> {
                    window.show()
                    // The window has content: if the scan still finds no input, the composer is
                    // genuinely missing or a hidden twin — fail fast to the next sink instead of
                    // holding the transcript for the cold-open window.
                    awaitInput(p, window, text, autoSend, isCancelled, onComplete, CONTENT_POLL_DEADLINE_MS)
                }
            }
            return
        }

        // No open window with content. The chat may still be one forced open away: a closed tool
        // window keeps its registration but no content, and a chat never opened in this IDE
        // session has no registration at all. Reopen it and deliver once the composer appears,
        // instead of failing straight to the balloon.
        if (forceOpenChat(p, text, autoSend, isCancelled, onComplete)) return

        dumpVisibleUi("no Copilot tool window found")
        return onComplete(Result.failure(NoCopilotWindowException()))
    }

    /**
     * Waits for the chat composer and injects the transcript into it, polling on the EDT for up to
     * [deadlineMs]. A freshly (re)opened window builds its content asynchronously — the very first
     * dictation with a closed chat used to find nothing (review #7) — so one retry is not enough
     * when the window was cold-opened; this keeps looking until the deadline. The chain's
     * settlement token is checked every round (review N19): once the chain has reported — the
     * safety timer fired, the transcript went to the balloon — polling stops and the sink backs
     * out instead of inserting twice.
     *
     * [window] is null only on the controller route of [forceOpenChat], where the tool-window
     * registration itself appears mid-poll (Copilot creates the window when it shows it); every
     * round then re-resolves it by the well-known chat ids.
     */
    private fun awaitInput(
        p: Project,
        window: ToolWindow?,
        text: String,
        autoSend: Boolean,
        isCancelled: () -> Boolean,
        onComplete: (Result<Unit>) -> Unit,
        deadlineMs: Long,
    ) {
        val deadline = System.currentTimeMillis() + deadlineMs

        fun poll() {
            if (isCancelled()) {
                log.warn("awaitInput: the chain settled while waiting for the composer; backing out")
                onComplete(Result.failure(SinkCancelledException()))
                return
            }
            val w = window ?: CopilotChatLocator.findChatToolWindow(p)
            if (w != null) {
                val input = CopilotChatLocator.findInput(w)
                if (input != null) {
                    onComplete(inject(p, input, text, autoSend, isCancelled))
                    return
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                dumpVisibleUi(
                    if (window != null) "no input found in tool window '${window.title}'"
                    else "no Copilot chat input appeared after the forced open",
                )
                onComplete(Result.failure(InputNotFoundException()))
                return
            }
            // The composer — and, on the controller route, the window registration itself — may
            // still be under construction. Poll on the EDT.
            Timer(OPEN_POLL_INTERVAL_MS.toInt()) { poll() }.apply { isRepeats = false }.start()
        }

        poll()
    }

    /**
     * The chat is closed — or was never opened in this IDE session, which registers no chat tool
     * window at all until it is opened the first time (verified: a dictation right after startup
     * found no tool window, and Copilot's controller only initialized once the chat was shown).
     * Force it open and let [awaitInput] deliver once the composer appears, instead of failing
     * straight to the balloon:
     *
     * 1. A registered-but-closed window keeps its id in [ToolWindowManager] (the stripe button
     *    stays); [ToolWindow.show] reopens it and Copilot rebuilds the content.
     * 2. With no registration at all — or a show() that failed — ask Copilot's own controller to
     *    show its window ([CopilotChatOpener], reflective); the registration appears once Copilot
     *    creates it, and the poll picks it up.
     *
     * Returns true when an open was requested — success is decided by the poll, and the balloon
     * stays the last resort when neither route can open anything.
     */
    private fun forceOpenChat(
        p: Project,
        text: String,
        autoSend: Boolean,
        isCancelled: () -> Boolean,
        onComplete: (Result<Unit>) -> Unit,
    ): Boolean {
        val registered = CopilotChatLocator.findChatToolWindow(p)
        if (registered != null && !registered.isDisposed) {
            log.info("insert: chat tool window '${registered.id}' is registered but has no content — forcing it open")
            val shown = runCatching { registered.show() }
                .onFailure { log.warn("insert: show() on the closed chat window failed (${it.javaClass.simpleName})", it) }
                .isSuccess
            if (shown) {
                awaitInput(p, registered, text, autoSend, isCancelled, onComplete, OPEN_POLL_DEADLINE_MS)
                return true
            }
            // show() failed — fall through to Copilot's own route.
        }
        if (CopilotChatOpener.showChatToolWindow(p)) {
            // The window and its registration appear once Copilot creates it — resolve by id.
            awaitInput(p, null, text, autoSend, isCancelled, onComplete, OPEN_POLL_DEADLINE_MS)
            return true
        }
        return false
    }

    /**
     * Commits a session-route input. The session route hands us Copilot's own composer (the
     * component its "prefill input" feature writes to), so it is always a verified composer and
     * auto-send is allowed — the same confidence the locator's Copilot-class-name tier carries.
     */
    private fun commit(
        p: Project,
        input: JTextComponent,
        text: String,
        autoSend: Boolean,
        isCancelled: () -> Boolean,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        onComplete(inject(p, ChatInput.Swing(input, verified = true), text, autoSend, isCancelled))
    }

    /**
     * The tool window whose content hosts [input], or null when it lives elsewhere (an editor tab,
     * or a host we cannot map). Used only to show a hidden host window before injecting — delivery
     * itself never depends on this, and every platform call is wrapped: a platform that lacks any
     * of these APIs just means "no host window found", never a failed delivery.
     *
     * [ToolWindowManager] has no "window for component" API (there is no `getToolWindowFor`), so
     * the mapping goes the other way: every registered window's content components, compared
     * against the input's Swing ancestors. `getContentManagerIfCreated` (present since well
     * before our 242 floor) avoids creating empty content managers on untouched windows.
     */
    private fun findHostWindow(project: Project, input: JComponent): ToolWindow? = runCatching {
        val manager = ToolWindowManager.getInstance(project)
        manager.toolWindowIds
            .asSequence()
            .mapNotNull { manager.getToolWindow(it) }
            .firstOrNull { window -> hosts(window, input) }
    }.getOrNull()

    private fun hosts(window: ToolWindow, input: JComponent): Boolean {
        val contents = window.contentManagerIfCreated?.contents ?: return false
        return contents.any { content ->
            val root = content.component
            root != null && isAncestorOrSelf(root, input)
        }
    }

    private fun isAncestorOrSelf(ancestor: JComponent, descendant: JComponent): Boolean {
        var node: Component? = descendant
        while (node != null) {
            if (node === ancestor) return true
            node = node.parent
        }
        return false
    }

    /**
     * One-line visibility description of a Swing component, for the logs: where it lives (attached
     * window or "DETACHED"), whether it is actually on screen, and its size. This is the line that
     * answers "why did the insert land nowhere?" — a DETACHED or not-showing input means we wrote
     * into a component nobody can see.
     */
    private fun describe(c: java.awt.Component): String {
        val window = SwingUtilities.getWindowAncestor(c)
        val where = when (window) {
            null -> "DETACHED (no window ancestor)"
            else -> "in ${window.javaClass.simpleName}${(window as? Frame)?.let { " '${it.title}'" } ?: ""} (showing=${window.isShowing})"
        }
        return "[${c.javaClass.name} showing=${c.isShowing} visible=${c.isVisible} size=${c.width}x${c.height} $where]"
    }

    /**
     * The visible-UI fallback: every top-level window on screen, searched for a Copilot chat input
     * that is actually *showing*. Used when the session API hands back a component that is not on
     * screen (an unmounted session card), and for hosts the tool-window scan cannot see — an
     * editor-tab chat has no tool window at all.
     *
     * Two kinds of input are collected, because Copilot 1.22's chat composer is *not* a
     * [JTextComponent] any more: the native composer is a `ChatInputEditor` — an editor-backed
     * [EditorTextField] (TextFieldWithCompletion → LanguageTextField → EditorTextField). The
     * JTextComponent sweep only ever found the hidden legacy twins; the editor sweep is what makes
     * the native UI reachable. Insertion into an [EditorTextField] goes through its [Editor]'s
     * document — the same document Copilot's own dictation writes to (its replaceRange is a plain
     * document.replaceString in a write action, and the editor listens to document changes), so
     * the insert is tracked by Copilot exactly like typed text.
     *
     * Matching mirrors [LenientChatLocator]'s Copilot tier: the class name must say "copilot" and
     * one of input/textarea/chat, so this never grabs the code editor or a search field. The
     * focused window wins when several windows each hold a candidate (the chat the user is
     * dictating into is the one they last touched); otherwise the first showing candidate. Within
     * one window, the editor-backed (native) composer wins over a legacy text field.
     */
    private fun findVisibleCopilotInput(): ChatInput? = runCatching {
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow
        val textFields = ArrayList<JTextComponent>()
        val editorFields = ArrayList<EditorTextField>()
        Window.getWindows().filter { it.isShowing }.forEach {
            collectInputCandidates(it, textFields, editorFields)
        }
        val swing = textFields.filter { it.isShowing && it.isEditable && it.isEnabled && isCopilotChatInput(it) }
        val editors = editorFields
            .filter { it.isShowing && it.isEnabled && isCopilotChatInput(it) }
            .mapNotNull { field ->
                val editor = field.editor
                if (editor != null && editor.document.isWritable) {
                    field to editor
                } else {
                    log.info("insert: visible Copilot editor field ${describe(field)} has no writable editor; skipping")
                    null
                }
            }
        swing.forEach { log.info("insert: visible-UI candidate (text) ${describe(it)}") }
        editors.forEach { log.info("insert: visible-UI candidate (editor) ${describe(it.first)}") }

        fun inFocusedWindow(c: Component): Boolean =
            focused != null && generateSequence<Component>(c) { it.parent }.any { it === focused }

        editors.firstOrNull { inFocusedWindow(it.first) }?.let { (field, editor) -> ChatInput.Editor(editor, field, verified = true) }
            ?: swing.firstOrNull { inFocusedWindow(it) }?.let { ChatInput.Swing(it, verified = true) }
            ?: editors.firstOrNull()?.let { (field, editor) -> ChatInput.Editor(editor, field, verified = true) }
            ?: swing.firstOrNull()?.let { ChatInput.Swing(it, verified = true) }
    }.getOrElse {
        log.warn("insert: visible-UI scan failed (${it.javaClass.simpleName})", it)
        null
    }

    private fun collectInputCandidates(
        root: java.awt.Container,
        text: MutableList<JTextComponent>,
        editors: MutableList<EditorTextField>,
    ) {
        if (root is JTextComponent) text.add(root)
        if (root is EditorTextField) editors.add(root)
        for (child in root.components) {
            if (child is java.awt.Container) collectInputCandidates(child, text, editors)
        }
    }

    /**
     * Failure-path diagnostic: dumps every on-screen text input — and every Copilot-named
     * component — in every showing window, so a dictation that lands nowhere still leaves a trail
     * in idea.log telling us what the visible UI actually is. Never throws, bounded output.
     */
    private fun dumpVisibleUi(reason: String) {
        runCatching {
            log.info("insert: $reason — dumping visible UI")
            var lines = 0
            for (window in Window.getWindows().filter { it.isShowing }) {
                val title = (window as? Frame)?.title ?: window.javaClass.simpleName
                val found = ArrayList<Component>()
                collectDumpCandidates(window, found)
                log.info("  window ${window.javaClass.simpleName} '$title': ${found.size} input/copilot component(s)")
                for (c in found.take(30)) {
                    log.info("    ${describe(c)}")
                    lines++
                }
                if (lines > 60) break
            }
        }.onFailure { log.warn("insert: failure dump failed (${it.javaClass.simpleName})", it) }
    }

    private fun collectDumpCandidates(root: java.awt.Container, into: MutableList<Component>) {
        if (root.isShowing &&
            (root is JTextComponent || root is EditorTextField || "copilot" in root.javaClass.name.lowercase())
        ) {
            into.add(root)
        }
        for (child in root.components) {
            if (child is java.awt.Container) collectDumpCandidates(child, into)
        }
    }

    /** Copilot's composer class names all carry "copilot" plus input/textarea/chat — same filter as [LenientChatLocator]. */
    private fun isCopilotChatInput(c: JComponent): Boolean {
        val n = c.javaClass.name.lowercase()
        return "copilot" in n && ("input" in n || "textarea" in n || "chat" in n)
    }

    private fun inject(p: Project, input: ChatInput, text: String, autoSend: Boolean, isCancelled: () -> Boolean): Result<Unit> {
        if (isCancelled()) {
            // Review N19: the chain has already settled — the safety timer fired and the
            // transcript reached the user via the balloon. Inserting now would deliver it
            // twice (and the Enter below would be the issue #7 risk). Back out; the chain
            // discards this result.
            log.warn("insert: backed out — the chain settled before this sink committed")
            return Result.failure(SinkCancelledException())
        }
        when (input) {
            is ChatInput.Swing -> {
                log.info("insert: Swing branch, target=${input.field.javaClass.name}")
                appendToSwing(input.field, text)
            }
            is ChatInput.Editor -> {
                log.info("insert: Editor branch, target=${input.editor.javaClass.name}")
                appendToEditor(p, input.editor, text)
            }
        }
        // For an editor-backed composer the key events must go to the editor's content component
        // (where the caret and the keybindings live), not to the wrapping EditorTextField panel.
        val focusTarget = (input as? ChatInput.Editor)?.editor?.contentComponent ?: input.component
        focusTarget.requestFocusInWindow()
        if (autoSend) {
            if (input.verified) {
                // Dispatch Enter on a *later* EDT round: Copilot's document listeners may still be
                // running from the insert, and an Enter dispatched before them can be lost or
                // misrouted (review #7).
                ApplicationManager.getApplication().invokeLater {
                    runCatching { dispatchEnter(focusTarget) }
                        .onFailure { log.warn("failed to dispatch the auto-send Enter", it) }
                }
            } else {
                // The input came from the locator's generic fallback: it may be any editable in a
                // Copilot-titled window (a search box, for instance). Injecting is fine; sending
                // from here is the risk the review flags (issue #7), so leave the Enter to the user.
                log.warn("autoSend suppressed: '${input.component.javaClass.name}' is not a verified Copilot composer")
            }
        }
        return Result.success(Unit)
    }

    private fun appendToSwing(field: JTextComponent, text: String) {
        val document = field.document
        val existing = field.text
        val prefix = when {
            existing.isBlank() -> ""
            existing.endsWith(" ") || existing.endsWith("\n") -> ""
            else -> " "
        }
        // Log lengths only — never the transcript or the user's existing prompt (AGENTS.md rule 8).
        log.info("appendToSwing: len ${existing.length} -> ${existing.length + prefix.length + text.length}")
        // Insert at the end rather than replacing the whole document: replacing wipes the undo
        // history and fires a replace-all event that can confuse Copilot's own listeners
        // (review #7). A null AttributeIterator is a plain text insert — the same call
        // JTextArea's own paste() makes.
        document.insertString(document.length, prefix + text, null)
        field.caretPosition = document.length
    }

    private fun appendToEditor(project: Project, editor: Editor, text: String) {
        WriteCommandAction.runWriteCommandAction(project) {
            val document = editor.document
            val offset = document.textLength
            val prefix = when {
                offset == 0 -> ""
                document.charsSequence[offset - 1].isWhitespace() -> ""
                else -> " "
            }
            log.info("appendToEditor: inserting at offset=$offset, docLen before=${document.textLength}")
            document.insertString(offset, prefix + text)
        }
        editor.caretModel.moveToOffset(editor.document.textLength)
    }

    private fun dispatchEnter(component: JComponent) {
        component.dispatchEvent(
            KeyEvent(component, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED),
        )
        component.dispatchEvent(
            KeyEvent(component, KeyEvent.KEY_RELEASED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED),
        )
    }

    private companion object {
        /**
         * How long a cold-opened chat gets to build its composer before the sink gives up. Kept
         * well inside the chain's 5 s safety timeout ([ChatSinkChain.SAFETY_TIMEOUT_MS]) so the
         * clipboard sink still has time to run if the open fails.
         */
        const val OPEN_POLL_DEADLINE_MS = 3_500L

        /** A window that already has content but shows no input: fail fast to the next sink. */
        const val CONTENT_POLL_DEADLINE_MS = 600L

        /** Poll interval while waiting for the composer (and, on the controller route, the window). */
        const val OPEN_POLL_INTERVAL_MS = 200L
    }
}
