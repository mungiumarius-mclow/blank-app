package com.psadiag.protocol

import android.util.Log
import com.psadiag.bluetooth.ELM327Manager

/** A diagnostic operation failed in a way the user should be told about. */
class DiagnosticException(message: String) : Exception(message)

/**
 * Manages Diagnostic Trouble Codes (DTC) reading and clearing.
 * Uses UDS services:
 *   - 19 02 {mask}: ReadDTCInformation (reportDTCByStatusMask)
 *   - 14 FF FF FF: ClearDiagnosticInformation
 */
class DTCManager(private val elm: ELM327Manager) {

    data class DTC(
        val code: String,           // e.g., "P0420"
        val rawBytes: String,       // e.g., "04 20 00"
        val failureType: Int,       // third DTC byte (failure type / symptom)
        val statusByte: Int,        // DTC status mask
        val description: String,    // Human-readable description
        val isActive: Boolean,      // Currently active
        val isPending: Boolean,     // Pending (not confirmed yet)
        val isStored: Boolean       // Stored in memory
    )

    /**
     * Read the DTCs of the currently selected ECU.
     *
     * @throws DiagnosticException if the ECU did not answer or refused, so that
     *         "no answer" is never shown to the user as "no faults".
     */
    suspend fun readDTCs(): List<DTC> {
        val request = "${PSAProtocol.UDS.READ_DTC_INFO}02%02X".format(RELEVANT_STATUS_MASK)
        return when (val reply = elm.requestUds(request)) {
            is ELM327Manager.UdsReply.NoResponse ->
                throw DiagnosticException("ECU-ul nu raspunde la citirea codurilor")
            is ELM327Manager.UdsReply.Negative ->
                throw DiagnosticException("ECU-ul a refuzat citirea codurilor (NRC 0x%02X)".format(reply.nrc))
            is ELM327Manager.UdsReply.Positive -> {
                val dtcs = parseDTCRecords(reply.data)
                Log.d(TAG, "Found ${dtcs.size} DTC(s)")
                dtcs
            }
        }
    }

    /**
     * Clear all DTCs. Sends UDS 14 FF FF FF (ClearDiagnosticInformation, all groups).
     *
     * NOTE: on clone adapters every request is transmitted on the functional
     * (broadcast) address 7DF, so every ECU on the diagnostic CAN that honours a
     * functional clear will clear its memory too, not only the selected one.
     */
    suspend fun clearDTCs(): Boolean {
        val reply = elm.requestUds("${PSAProtocol.UDS.CLEAR_DTC}FFFFFF")
        val success = reply is ELM327Manager.UdsReply.Positive
        if (!success) Log.w(TAG, "DTC clear failed: $reply")
        return success
    }

    companion object {
        private const val TAG = "DTCManager"

        private const val STATUS_TEST_FAILED = 0x01
        private const val STATUS_PENDING = 0x04
        private const val STATUS_CONFIRMED = 0x08

        /**
         * Only faults that are failing now, pending or confirmed. With mask FF the ECU
         * lists every DTC it supports ("test not completed" bits), which is not a fault list.
         */
        const val RELEVANT_STATUS_MASK = STATUS_TEST_FAILED or STATUS_PENDING or STATUS_CONFIRMED

        /**
         * Parse a positive answer to 19 02: 59 02 {availabilityMask} then one record per DTC.
         * A UDS DTC record is 4 bytes: 3 DTC bytes (high, middle, failure type) + 1 status byte.
         */
        fun parseDTCRecords(response: List<Int>): List<DTC> {
            if (response.size < 3 || response[0] != 0x59) return emptyList()

            val dtcList = mutableListOf<DTC>()
            var i = 3
            while (i + 3 < response.size) {
                val high = response[i]
                val mid = response[i + 1]
                val failureType = response[i + 2]
                val status = response[i + 3]
                i += 4

                if (status and RELEVANT_STATUS_MASK == 0) continue

                val code = decodeDTC(high, mid)
                dtcList.add(
                    DTC(
                        code = code,
                        rawBytes = "%02X %02X %02X".format(high, mid, failureType),
                        failureType = failureType,
                        statusByte = status,
                        description = PSA_DTC_DESCRIPTIONS[code] ?: "Cod necunoscut",
                        isActive = (status and STATUS_TEST_FAILED) != 0,
                        isPending = (status and STATUS_PENDING) != 0,
                        isStored = (status and STATUS_CONFIRMED) != 0
                    )
                )
            }
            return dtcList
        }

        /**
         * Decode the first 2 DTC bytes into standard format (P/C/B/U + 4 hex digits).
         * Byte1: [TT][CC][XXXX] where TT=type, CC=second digit. Byte2: [XXXX][XXXX]
         */
        fun decodeDTC(highByte: Int, lowByte: Int): String {
            val prefix = "PCBU"[(highByte shr 6) and 0x03]
            val secondDigit = (highByte shr 4) and 0x03
            return "%c%d%X%02X".format(prefix, secondDigit, highByte and 0x0F, lowByte)
        }

        val PSA_DTC_DESCRIPTIONS = mapOf(
            // Engine / Powertrain
            "P0100" to "Mass Air Flow Circuit Malfunction",
            "P0105" to "MAP Sensor Circuit Malfunction",
            "P0110" to "Intake Air Temperature Circuit Malfunction",
            "P0115" to "Engine Coolant Temperature Circuit Malfunction",
            "P0120" to "Throttle Position Sensor Circuit Malfunction",
            "P0130" to "O2 Sensor Circuit Malfunction (Bank 1 Sensor 1)",
            "P0170" to "Fuel Trim Malfunction (Bank 1)",
            "P0190" to "Fuel Rail Pressure Sensor Circuit Malfunction",
            "P0215" to "Engine Shutoff Solenoid Malfunction",
            "P0220" to "Throttle Position Sensor B Circuit Malfunction",
            "P0234" to "Turbocharger Overboost Condition",
            "P0235" to "Turbocharger Boost Sensor A Circuit Malfunction",
            "P0299" to "Turbocharger Underboost Condition",
            "P0380" to "Glow Plug Circuit Malfunction",
            "P0400" to "EGR Flow Malfunction",
            "P0401" to "EGR Insufficient Flow",
            "P0402" to "EGR Excessive Flow",
            "P0420" to "Catalyst Efficiency Below Threshold",
            "P0470" to "Exhaust Pressure Sensor Malfunction",
            "P0480" to "Cooling Fan Relay Circuit Malfunction",
            "P0500" to "Vehicle Speed Sensor Malfunction",
            "P0600" to "Serial Communication Link Malfunction",
            "P0700" to "Transmission Control System Malfunction",
            // DPF related
            "P1434" to "DPF Differential Pressure Sensor",
            "P1497" to "DPF Soot Accumulation Too High",
            "P1498" to "DPF Regeneration Failure",
            "P2002" to "DPF Efficiency Below Threshold",
            "P2452" to "DPF Differential Pressure Sensor Circuit",
            "P2463" to "DPF Soot Accumulation",
            // PSA specific
            "P0049" to "Turbocharger Wastegate Actuator",
            "P0069" to "MAP/Barometric Pressure Correlation",
            "P0093" to "Fuel System Large Leak Detected",
            "P0251" to "Injection Pump Fuel Metering Control A Malfunction",
            "P1164" to "Fuel Rail Pressure Too Low",
            "P1165" to "Fuel Rail Pressure Too High",
            "P1351" to "Glow Plug Control Module",
            "U0001" to "High Speed CAN Communication Bus",
            "U0100" to "Lost Communication With ECM/PCM",
            "U0121" to "Lost Communication With ABS",
            "U0140" to "Lost Communication With BCM"
        )
    }
}
