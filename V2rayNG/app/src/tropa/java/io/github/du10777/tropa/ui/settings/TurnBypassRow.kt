package io.github.du10777.tropa.ui.settings

/** How the "White-list bypass" row of the settings looks (design §6, owner's question 2). */
enum class TurnBypassRow { ON, OFF, UNSUPPORTED }

/**
 * The server of the connection did not send Tropa-Turn: the row is shown inactive with
 * "the server does not support it" (owner's answer 25.12.2026 to question 6, variant b).
 */
const val SHOW_BYPASS_ROW_WITHOUT_SERVER = true

/** The row for the settings, null = not shown. */
fun turnBypassRow(supported: Boolean, enabled: Boolean, showUnsupported: Boolean = SHOW_BYPASS_ROW_WITHOUT_SERVER): TurnBypassRow? = when {
    supported -> if (enabled) TurnBypassRow.ON else TurnBypassRow.OFF
    showUnsupported -> TurnBypassRow.UNSUPPORTED
    else -> null
}
