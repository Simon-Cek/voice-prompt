package io.github.simoncek.voiceprompt.sink

import javax.swing.text.JTextComponent

/**
 * Test doubles for the duck-typed tail of Copilot's session route (see
 * [com.github.copilot.agent.session.CopilotAgentSessionManager] for why they exist). The reflective
 * route only cares about method names — `getComponent`, `getInputPanel`, `getTextInputArea` — so
 * these stubs carry the real names without pulling Copilot's real class names into the test
 * sources. The Kotlin properties generate exactly those getters.
 */
class StubSessionController(val component: StubSessionComponent)

class StubSessionComponent(val inputPanel: StubInputPanel)

class StubInputPanel(val textInputArea: JTextComponent)