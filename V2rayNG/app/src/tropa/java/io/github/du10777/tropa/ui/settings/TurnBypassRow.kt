package io.github.du10777.tropa.ui.settings

/** How the "White-list bypass" row of the settings looks (design §6, owner's question 2). */
enum class TurnBypassRow { ON, OFF, UNSUPPORTED }

/**
 * The open question to the owner (design §8 п. 3): the server of the connection did not send
 * Tropa-Turn — hide the row (false) or show it inactive with "the server does not support it" (true).
 * Hidden until the owner answers.
 */
const val SHOW_BYPASS_ROW_WITHOUT_SERVER = false

/** The row for the settings, null = not shown. */
fun turnBypassRow(supported: Boolean, enabled: Boolean, showUnsupported: Boolean = SHOW_BYPASS_ROW_WITHOUT_SERVER): TurnBypassRow? = when {
    supported -> if (enabled) TurnBypassRow.ON else TurnBypassRow.OFF
    showUnsupported -> TurnBypassRow.UNSUPPORTED
    else -> null
}
