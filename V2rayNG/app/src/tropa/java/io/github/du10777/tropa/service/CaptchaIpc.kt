package io.github.du10777.tropa.service

import android.content.Context
import android.content.Intent

/**
 * The captcha screen (UI process) talks to the watchdog (`:daemon` process) with the same
 * package-local broadcast to [TropaServiceEventsReceiver] the other UI-to-watchdog calls use.
 * The receiver is not exported: only this app (and root) can send it. The answer travels in the
 * intent only, never into the log.
 */
object CaptchaIpc {
    const val ACTION = "io.github.du10777.tropa.action.CAPTCHA"
    const val EXTRA_EVENT = "event"
    const val EXTRA_ANSWER = "answer"
    const val EXTRA_KIND = "kind"
    const val EXTRA_ID = "id"
    const val SHOWN = "shown"
    const val SOLVED = "solved"
    const val REFUSED = "refused"

    /** The watchdog's side: what the screen asks of the bypass machine. */
    interface Target {
        fun captchaShown(kind: String?)
        /** [id]: the wrapper's number of the captcha the screen showed. */
        fun solveCaptcha(id: Long, answer: String)
        fun refuseCaptcha(id: Long)
    }

    // The receiver is addressed by its component, as the Wi-Fi answer of TropaNotifier is: its
    // manifest intent-filter has no CAPTCHA action, so a package-only broadcast never reached
    // `:daemon` (stand, task 26: neither "shown" nor "solved" arrived; Robolectric did not catch it).
    fun intent(context: Context, event: String, answer: String? = null, kind: String? = null, id: Long? = null): Intent =
        Intent(ACTION).setClassName(context, TropaServiceEventsReceiver::class.java.name).apply {
            putExtra(EXTRA_EVENT, event)
            answer?.let { putExtra(EXTRA_ANSWER, it) }
            kind?.let { putExtra(EXTRA_KIND, it) }
            id?.let { putExtra(EXTRA_ID, it) }
        }

    fun shown(context: Context, kind: String?) = context.sendBroadcast(intent(context, SHOWN, kind = kind))

    fun solve(context: Context, id: Long, answer: String) = context.sendBroadcast(intent(context, SOLVED, answer = answer, id = id))

    fun refuse(context: Context, id: Long) = context.sendBroadcast(intent(context, REFUSED, id = id))

    /** The receiver's side; an empty answer is not sent on. */
    fun handle(intent: Intent, target: Target) {
        if (intent.action != ACTION) return
        when (intent.getStringExtra(EXTRA_EVENT)) {
            SHOWN -> target.captchaShown(intent.getStringExtra(EXTRA_KIND))
            SOLVED -> intent.getStringExtra(EXTRA_ANSWER)?.trim()?.takeIf { it.isNotEmpty() }?.let { target.solveCaptcha(intent.getLongExtra(EXTRA_ID, 0L), it) }
            REFUSED -> target.refuseCaptcha(intent.getLongExtra(EXTRA_ID, 0L))
        }
    }
}

/**
 * How the person learns that VK asks for a captcha (design §8, item 1 — the owner's open question,
 * pictures `q7-*`): a) one notification, b) a "Подтвердить" button in the blue card of the main
 * screen, c) both. Until the owner answers — c) (the recommendation).
 */
object CaptchaNotice {
    enum class Mode { NOTIFICATION, BUTTON, BOTH }

    /** The flag of the open question: change here when the owner answers. */
    val MODE = Mode.BOTH

    fun notification(mode: Mode = MODE): Boolean = mode != Mode.BUTTON

    fun button(mode: Mode = MODE): Boolean = mode != Mode.NOTIFICATION
}
