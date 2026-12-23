package inc.`fun`.joyride.agent.realtime

import inc.`fun`.joyride.agent.engine.AgentAction
import inc.`fun`.joyride.agent.engine.OpenAppAction
import inc.`fun`.joyride.agent.engine.PressKeyAction
import inc.`fun`.joyride.agent.engine.ScreenSnapshot
import inc.`fun`.joyride.agent.engine.ScrollAction
import inc.`fun`.joyride.agent.engine.TapAction
import inc.`fun`.joyride.agent.engine.TypeTextAction

/**
 * Maps native tool actions to the same fingerprint space as local intents so duplicate and
 * superseded cloud tool calls can be recognized without executing the device action twice.
 */
object ActionFingerprints {
    fun of(
        action: AgentAction,
        snapshot: ScreenSnapshot?,
        canonicalApp: (String) -> String = { LocalCommandParser.normalizeArg(it) },
    ): String? = when (action) {
        is OpenAppAction -> LocalCommandParser.fingerprint(LocalIntentKind.OPEN_APP, canonicalApp(action.app))
        is ScrollAction -> when (action.direction.trim().lowercase()) {
            "up" -> LocalCommandParser.fingerprint(LocalIntentKind.SCROLL_UP, "")
            "down" -> LocalCommandParser.fingerprint(LocalIntentKind.SCROLL_DOWN, "")
            else -> null
        }
        is PressKeyAction -> when (val key = action.key.trim().lowercase()) {
            "back" -> LocalCommandParser.fingerprint(LocalIntentKind.BACK, "")
            "home" -> LocalCommandParser.fingerprint(LocalIntentKind.HOME, "")
            "search" -> LocalCommandParser.fingerprint(LocalIntentKind.OPEN_SEARCH, "")
            "enter", "return", "done", "next", "previous", "tab", "escape", "delete", "backspace" ->
                LocalCommandParser.fingerprint(LocalIntentKind.PRESS_KEY, if (key == "return") "enter" else key)
            else -> null
        }
        is TypeTextAction -> LocalCommandParser.fingerprint(LocalIntentKind.SEARCH_FOR, action.text)
        // fill_field is never executed by the local fast path, so it has no local fingerprint
        // space. Mapping it to SEARCH_FOR could wrongly block an unrelated search intent.
        is inc.`fun`.joyride.agent.engine.FillFieldAction -> null
        is inc.`fun`.joyride.agent.engine.SearchMemoryAction,
        is inc.`fun`.joyride.agent.engine.SaveMemoryAction,
        is inc.`fun`.joyride.agent.engine.UpdateMemoryAction,
        is inc.`fun`.joyride.agent.engine.ForgetMemoryAction -> null
        is TapAction -> {
            val label = snapshot?.element(action.elementId)?.label.orEmpty()
            if (label.isNotBlank()) LocalCommandParser.fingerprint(LocalIntentKind.TAP_LABEL, label) else null
        }
        else -> null
    }
}
