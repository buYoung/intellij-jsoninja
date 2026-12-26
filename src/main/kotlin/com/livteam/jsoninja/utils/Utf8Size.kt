package com.livteam.jsoninja.utils

/** Count UTF-8 bytes without allocating another copy of an editor document. */
internal fun utf8SizeBytes(text: CharSequence): Long {
    var bytes = 0L
    var offset = 0
    while (offset < text.length) {
        val ch = text[offset++]
        bytes += when {
            ch.code < 0x80 -> 1
            ch.code < 0x800 -> 2
            ch.isHighSurrogate() && offset < text.length && text[offset].isLowSurrogate() -> {
                offset++
                4
            }
            ch.isSurrogate() -> 1 // UTF-8 replaces malformed UTF-16 with '?'.
            else -> 3
        }
    }
    return bytes
}
