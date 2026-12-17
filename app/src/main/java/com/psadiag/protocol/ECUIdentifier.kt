package com.psadiag.protocol

import com.psadiag.bluetooth.ELM327Manager

/**
 * Identifies an ECU by reading its part number (F080), calibration (F0FE)
 * and hardware number (F091) with UDS ReadDataByIdentifier (service 22).
 */
class ECUIdentifier(private val elm: ELM327Manager) {

    companion object {
        const val NOT_AVAILABLE = "N/A"
    }

    data class ECUIdentification(
        val partNumber: String = "Unknown",
        val calibration: String = "Unknown",
        val hardwareNumber: String = "Unknown",
        val protocolType: String = "UDS"
    ) {
        /** True if the ECU delivered at least one identification field. */
        val hasData: Boolean
            get() = listOf(partNumber, calibration, hardwareNumber).any { it != NOT_AVAILABLE && it != "Unknown" }
    }

    /**
     * Identify the currently selected ECU.
     * The caller selects the ECU and opens the diagnostic session.
     */
    suspend fun identify(): ECUIdentification {
        return ECUIdentification(
            partNumber = readDID(PSAProtocol.DIDs.ECU_PART_NUMBER),
            calibration = readDID(PSAProtocol.DIDs.ECU_CALIBRATION),
            hardwareNumber = readDID(PSAProtocol.DIDs.ECU_HARDWARE_NUMBER)
        )
    }

    /**
     * Read a DID and return it as text: ASCII if the content is printable, hex otherwise
     * (PSA identification zones are often packed BCD/binary rather than ASCII).
     */
    private suspend fun readDID(did: String): String {
        val reply = elm.requestUds("${PSAProtocol.UDS.READ_DATA_BY_ID}$did")
        if (reply !is ELM327Manager.UdsReply.Positive) return NOT_AVAILABLE

        // Skip response code (62) and DID (2 bytes)
        val dataBytes = reply.data.drop(3)
        if (dataBytes.isEmpty()) return NOT_AVAILABLE

        val printable = dataBytes.filter { it in 0x20..0x7E }
        return if (printable.size * 2 >= dataBytes.size) {
            printable.map { it.toChar() }.joinToString("").trim().ifEmpty { NOT_AVAILABLE }
        } else {
            dataBytes.joinToString("") { "%02X".format(it) }
        }
    }
}
