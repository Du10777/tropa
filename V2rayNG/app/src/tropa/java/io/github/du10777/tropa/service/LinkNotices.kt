package io.github.du10777.tropa.service

/**
 * When to post "connection lost" and "connection restored" (TropaNotifier).
 *
 * Data through VK calls counts as a connection (design §6). The bypass may go up and down
 * for a while (BYPASS ↔ BYPASS_FAILED); then the person must not get a pair of notices on
 * every turn. So an outage of the bypass is announced only when it lasts [graceMs], and
 * within [flapWindowMs] after a "restored" only when it lasts [flapHoldMs]. The usual
 * outages (no server, no internet) are announced at once, as before.
 */
class LinkNotices(
    private val now: () -> Long,
    private val post: (lost: Boolean) -> Unit,
    private val graceMs: Long = GRACE_MS,
    private val flapWindowMs: Long = FLAP_WINDOW_MS,
    private val flapHoldMs: Long = FLAP_HOLD_MS,
) {
    private var everUp = false
    private var lostShown = false
    private var downSince = 0L
    private var restoredAt = Long.MIN_VALUE / 2

    /** The data goes through (a usual server or the bypass). */
    fun up() {
        everUp = true
        downSince = 0L
        if (lostShown) {
            lostShown = false
            restoredAt = now()
            post(false)
        }
    }

    /**
     * No data goes through. [smooth] = an outage of the bypass, announced only when it lasts;
     * call again on every round, the delayed notice goes out then.
     */
    fun down(smooth: Boolean = false) {
        if (!everUp || lostShown) return
        val t = now()
        if (downSince == 0L) downSince = t
        val hold = when {
            !smooth -> 0L
            t - restoredAt < flapWindowMs -> flapHoldMs
            else -> graceMs
        }
        if (t - downSince >= hold) {
            lostShown = true
            post(true)
        }
    }

    companion object {
        const val GRACE_MS = 60_000L
        const val FLAP_WINDOW_MS = 10 * 60_000L
        const val FLAP_HOLD_MS = 5 * 60_000L
    }
}
