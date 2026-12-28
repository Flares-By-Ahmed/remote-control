package com.example.remotecontrol

/**
 * Pairing data from a scanned QR code. Matches pairing_payload() in
 * agent/remotecontrol/qr.py:
 *
 *   rc1:<code>:<host_id>:<host>:<port>:<helper_port>:<mac>
 */
data class QrPairing(
    val code: String,
    val hostId: String,
    val host: String,
    val port: Int,
    val helperPort: Int,
    val mac: String,
)

private val QR_HOST_ID_RE = Regex("^[0-9a-f]{16}$")
private val QR_MAC_RE = Regex("^[0-9a-f]{12}$")
private val QR_HOST_RE = Regex("^[A-Za-z0-9.-]{1,253}$")

fun parseQrPairing(text: String): QrPairing? {
    val parts = text.trim().split(":")
    if (parts.size != 7 || parts[0] != "rc1") return null
    val code = parts[1]
    if (code.length !in 6..64 || code.any { it.isWhitespace() }) return null
    val hostId = parts[2].lowercase()
    if (!QR_HOST_ID_RE.matches(hostId)) return null
    val host = parts[3]
    if (!QR_HOST_RE.matches(host)) return null
    val port = parts[4].toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    val helperPort = parts[5].toIntOrNull() ?: return null
    if (helperPort !in 0..65535) return null
    val mac = parts[6].lowercase()
    if (mac.isNotEmpty() && !QR_MAC_RE.matches(mac)) return null
    return QrPairing(code, hostId, host, port, helperPort, mac)
}
