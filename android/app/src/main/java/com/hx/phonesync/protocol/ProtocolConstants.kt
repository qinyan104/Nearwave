package com.hx.phonesync.protocol

object ProtocolConstants {
    const val MDNS_SERVICE_TYPE = "_phonesync._tcp."
    const val CONTROL_PORT = 48190
    const val FILE_PORT = 48191
    const val MAX_CLIPBOARD_BYTES = 10 * 1024 * 1024
    const val ECHO_SUPPRESS_WINDOW_MS = 3000L
    const val PAIRING_CODE_TTL_MS = 120_000L
}
