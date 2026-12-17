package com.psadiag.protocol

/**
 * Parses raw ELM327 output (ATH1 / ATS1) into reassembled ISO-TP (ISO 15765-2) messages.
 *
 * Pure Kotlin, no Android dependencies, so it can be unit tested on the JVM.
 *
 * Why this matters:
 *  - The PCI length must be honoured. CAN frames are always padded to 8 bytes, so taking
 *    "everything after the PCI byte" appends padding to the payload (phantom DTCs, garbage
 *    at the end of part numbers).
 *  - "Response pending" (7F xx 78) is followed by the real answer in the same ELM response;
 *    the two must not be concatenated.
 */
object ElmResponseParser {

    data class Message(
        val source: String,        // CAN ID of the sender ("7E8"), empty if headers are off
        val payload: List<Int>,    // UDS bytes, without PCI and without padding
        val complete: Boolean      // false if a multi-frame message is missing consecutive frames
    ) {
        val isNegative: Boolean get() = payload.isNotEmpty() && payload[0] == 0x7F
        val isResponsePending: Boolean get() = payload.size >= 3 && isNegative && payload[2] == 0x78
    }

    private class Pending(val total: Int, val data: MutableList<Int>)

    private val WHITESPACE = "\\s+".toRegex()

    private fun String.isHex() = isNotEmpty() && all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }

    /**
     * Reassemble every ISO-TP message found in an ELM327 response.
     * Non-data lines ("NO DATA", "CAN ERROR", "STOPPED", "OK"...) are ignored.
     */
    fun parseMessages(response: String): List<Message> {
        val done = mutableListOf<Message>()
        val pending = LinkedHashMap<String, Pending>()

        for (rawLine in response.lineSequence()) {
            val tokens = rawLine.trim().split(WHITESPACE).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) continue

            var start = 0
            var source = ""
            if (tokens[0].length == 3 && tokens[0].isHex()) {
                source = tokens[0].uppercase()
                start = 1
            }

            val bytes = ArrayList<Int>(8)
            var valid = true
            for (i in start until tokens.size) {
                val t = tokens[i]
                if (t.length != 2 || !t.isHex()) {
                    valid = false
                    break
                }
                bytes.add(t.toInt(16))
            }
            if (!valid || bytes.isEmpty()) continue

            val pci = bytes[0]
            when (pci and 0xF0) {
                0x00 -> { // Single frame
                    val len = pci and 0x0F
                    if (len == 0) continue
                    val payload = bytes.drop(1).take(len)
                    done.add(Message(source, payload, payload.size == len))
                }
                0x10 -> { // First frame
                    if (bytes.size < 2) continue
                    pending.remove(source)?.let { done.add(Message(source, it.data, false)) }
                    val total = ((pci and 0x0F) shl 8) or bytes[1]
                    val data = bytes.drop(2).take(total).toMutableList()
                    pending[source] = Pending(total, data)
                }
                0x20 -> { // Consecutive frame
                    val p = pending[source] ?: continue
                    for (i in 1 until bytes.size) {
                        if (p.data.size >= p.total) break
                        p.data.add(bytes[i])
                    }
                    if (p.data.size >= p.total) {
                        done.add(Message(source, p.data, true))
                        pending.remove(source)
                    }
                }
                // 0x30 = flow control: nothing to do
            }
        }

        // Multi-frame messages that never completed (flow control did not work)
        for ((source, p) in pending) {
            done.add(Message(source, p.data, false))
        }
        return done
    }

    /**
     * The final UDS answer in a response: first message from [expectedSource]
     * (any source if null) that is not a "response pending" notification.
     */
    fun firstMessage(response: String, expectedSource: String? = null): Message? {
        return parseMessages(response).firstOrNull { msg ->
            msg.payload.isNotEmpty() &&
                !msg.isResponsePending &&
                (expectedSource.isNullOrEmpty() || msg.source.isEmpty() ||
                    msg.source.equals(expectedSource, ignoreCase = true))
        }
    }
}
