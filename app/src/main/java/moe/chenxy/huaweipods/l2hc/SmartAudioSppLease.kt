package moe.chenxy.huaweipods.l2hc

/** A connection attempt owns the channel before it is ready; otherwise two clients deadlock. */
internal class SmartAudioSppLease {
    private data class State(
        val mac: String,
        val epoch: String,
        val at: Long,
        val ready: Boolean,
        val wanted: Boolean,
        val unreadySince: Long,
    )
    @Volatile private var state: State? = null
    val epoch: String? get() = state?.epoch

    @Synchronized fun observe(
        address: String?,
        epoch: String,
        at: Long,
        now: Long,
        ready: Boolean,
        wanted: Boolean,
    ): Boolean {
        val mac = SmartAudioHvsContract.address(address) ?: return false
        if (epoch.length !in 1..64 || !SmartAudioHvsContract.fresh(at, now)) return false
        val old = state
        if (old != null && at < old.at) return false
        if (old != null && at == old.at && (old.epoch != epoch || old.mac != mac)) return false
        val effectiveWanted = wanted || ready
        val unreadySince = when {
            ready || !effectiveWanted -> 0L
            old != null &&
                SmartAudioHvsContract.matches(old.mac, mac) &&
                old.epoch == epoch &&
                !old.ready &&
                old.wanted &&
                old.unreadySince > 0L -> old.unreadySince
            else -> at
        }
        state = State(mac, epoch, at, ready, effectiveWanted, unreadySince)
        return true
    }

    fun reserved(address: String?, now: Long): Boolean {
        val s = state ?: return false
        if (!SmartAudioHvsContract.matches(s.mac, address) ||
            !s.wanted ||
            !SmartAudioHvsContract.fresh(s.at, now)
        ) {
            return false
        }
        if (s.ready) return true
        return s.unreadySince > 0L && now - s.unreadySince <= MAX_PRE_READY_MS
    }

    fun available(address: String?, now: Long): Boolean {
        val s = state ?: return false
        return SmartAudioHvsContract.matches(s.mac, address) && s.ready && SmartAudioHvsContract.fresh(s.at, now)
    }

    @Synchronized fun clear() { state = null }

    companion object {
        internal const val MAX_PRE_READY_MS = 10_000L
    }
}
