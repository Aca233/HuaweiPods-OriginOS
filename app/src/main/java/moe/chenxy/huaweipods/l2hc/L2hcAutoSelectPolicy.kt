package moe.chenxy.huaweipods.l2hc

import java.util.concurrent.ConcurrentHashMap

internal const val L2HC_CODEC_PRIORITY_HIGHEST = 1_000_000
internal const val L2HC_AUTO_SELECT_PRIORITY = L2HC_CODEC_PRIORITY_HIGHEST - 1
internal const val L2HC_MAX_CONFIG_PRIORITY = L2HC_CODEC_PRIORITY_HIGHEST
internal const val L2HC_SOURCE_CODEC_TYPE_INVALID = 1_000_000

internal fun l2hcTargetCodecPriority(forAutoSelect: Boolean): Int =
    if (forAutoSelect) L2HC_AUTO_SELECT_PRIORITY else L2HC_MAX_CONFIG_PRIORITY

internal fun shouldLoadL2hcHooks(l2hcEnabled: Boolean): Boolean = l2hcEnabled

/**
 * Tracks both:
 * 1. Persistent runtime codec preference (`runtimePreferAac`, set by the in-app L2HC <-> AAC
 *    runtime switch) which survives brief pauses/reconnects until the user switches back to L2HC
 *    (in-app or in System Developer Options).
 * 2. Ephemeral per-device manual codec selections made outside our auto-select path (such as
 *    switching to AAC/SBC in System Developer Options) so `codecConfigUpdated` stops forcing L2HC
 *    back onto the active connection until the user picks L2HC/System Default or reconnects.
 */
internal class L2hcAutoSelectPolicy {
    private val suppressedAddresses = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var runtimePreferAac: Boolean = false

    fun setRuntimePreferAac(preferAac: Boolean) {
        runtimePreferAac = preferAac
        if (!preferAac) {
            suppressedAddresses.clear()
        }
    }

    fun isRuntimePreferAac(): Boolean = runtimePreferAac

    fun suppress(address: String?) {
        val normalized = normalizeAddress(address) ?: return
        suppressedAddresses.add(normalized)
    }

    fun unsuppress(address: String?) {
        val normalized = normalizeAddress(address) ?: return
        suppressedAddresses.remove(normalized)
    }

    fun onExternalCodecPreference(
        address: String?,
        codecType: Int,
        hasExtendedCodecType: Boolean,
        isL2hc: Boolean,
    ) {
        val normalized = normalizeAddress(address) ?: return
        when {
            isL2hc -> {
                runtimePreferAac = false
                suppressedAddresses.remove(normalized)
            }
            codecType == L2HC_SOURCE_CODEC_TYPE_INVALID && !hasExtendedCodecType -> {
                runtimePreferAac = false
                suppressedAddresses.remove(normalized)
            }
            else -> suppressedAddresses.add(normalized)
        }
    }

    fun isSuppressed(address: String?): Boolean {
        if (runtimePreferAac) return true
        val normalized = normalizeAddress(address) ?: return false
        return normalized in suppressedAddresses
    }

    fun onDisconnected(address: String?) {
        val normalized = normalizeAddress(address) ?: return
        suppressedAddresses.remove(normalized)
    }

    fun clearAll() {
        runtimePreferAac = false
        suppressedAddresses.clear()
    }

    private fun normalizeAddress(address: String?): String? =
        address?.trim()?.takeIf(String::isNotEmpty)?.uppercase()
}
