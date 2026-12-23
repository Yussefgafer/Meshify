package com.p2p.meshify.feature.discovery

/**
 * How a peer address should be shown as the discovery row subtitle.
 *
 * The raw peer address comes from transport resolution and can be an IPv6
 * link-local address carrying an interface zone suffix (for example
 * `fe80::1ff:fe23:4567:890a%wlan0`). That suffix is an interface detail,
 * not something a user needs to read, and the full address is long enough
 * to wrap over the transport badge. The UI maps [LocalNetwork] and
 * [Unavailable] to localized strings; [Address] is shown as-is.
 */
internal sealed interface PeerAddressDisplay {
    /** Show this address text (IPv4, global IPv6 without a zone, BLE MAC, or other opaque value). */
    data class Address(
        val text: String,
    ) : PeerAddressDisplay

    /** IPv6 link-local peer on this network: show a friendly label instead of the raw address. */
    data object LocalNetwork : PeerAddressDisplay

    /** No usable address: show a friendly fallback instead of a blank or placeholder value. */
    data object Unavailable : PeerAddressDisplay
}

/**
 * Classifies [address] for display in the discovery list.
 *
 * The `%zone` suffix is stripped first, then any brackets around an
 * IPv6 literal are removed (including a trailing `]:port`), and only
 * then is the cleaned core value checked for emptiness or `unknown`.
 * The `%zone` suffix is never part of the result. IPv6 link-local
 * addresses (`fe80::/10`, with or without a zone) map to
 * [PeerAddressDisplay.LocalNetwork] because the raw value is long and
 * only meaningful to the local link. Blank and `unknown` inputs map to
 * [PeerAddressDisplay.Unavailable]. Everything else (IPv4, global IPv6
 * with the zone stripped, BLE MAC addresses, and other opaque values)
 * is returned trimmed and zone-free.
 */
internal fun formatPeerAddressForDisplay(address: String): PeerAddressDisplay {
    val withoutZone = address.trim().substringBefore(ZONE_SEPARATOR).trim()
    val coreAddress = withoutZone.stripBrackets().trim()
    if (coreAddress.isEmpty() || coreAddress.equals(UNKNOWN_ADDRESS, ignoreCase = true)) {
        return PeerAddressDisplay.Unavailable
    }

    return if (isIpv6LinkLocal(coreAddress)) {
        PeerAddressDisplay.LocalNetwork
    } else {
        PeerAddressDisplay.Address(coreAddress)
    }
}

/**
 * Removes the brackets around an IPv6 literal. Zone stripping runs
 * first, so a trailing `]` or `:port` after the closing bracket may
 * already be gone; cutting at the closing bracket handles both cases.
 */
private fun String.stripBrackets(): String =
    if (startsWith("[")) substringBefore(']').removePrefix("[") else this

private const val UNKNOWN_ADDRESS = "unknown"
private const val ZONE_SEPARATOR = '%'

/** True for IPv6 link-local addresses in `fe80::/10` (first hextet `fe80`..`febf`). */
private fun isIpv6LinkLocal(addressWithoutZone: String): Boolean {
    if (!addressWithoutZone.contains(':')) return false
    val firstHextet = addressWithoutZone.substringBefore(':').toIntOrNull(16) ?: return false
    return firstHextet in 0xFE80..0xFEBF
}
