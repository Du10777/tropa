package io.github.du10777.tropa.service

/**
 * Tells when the phone's own network changes under the VPN. The watchdog's default network may be
 * the VPN itself: it outlives the network under it, so losing that network (or a new one) brings no
 * onLost/onAvailable, only onCapabilitiesChanged of the VPN. Fed the key of the network under the VPN
 * ("none" when there is none) on every callback, true when it differs from the last one.
 */
class UnderlyingChange {
    private var last: String? = null

    @Synchronized
    fun update(key: String): Boolean {
        val changed = last != null && key != last
        last = key
        return changed
    }

    /** A new watch session: the first key it sees is the start, not a change. */
    @Synchronized
    fun reset() {
        last = null
    }
}
