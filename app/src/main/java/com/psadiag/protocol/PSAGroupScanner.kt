package com.psadiag.protocol

import android.util.Log
import com.psadiag.bluetooth.ELM327Manager

/**
 * Scans for active DID groups (0-F) on the currently selected ECU.
 * Sends 22Dx00 for each group and classifies the answer.
 */
class PSAGroupScanner(private val elm: ELM327Manager) {

    companion object {
        private const val TAG = "PSAGroupScanner"

        // The DID exists but cannot be read right now (conditions not correct / security access)
        private val NRC_EXISTS_BUT_LOCKED = setOf(0x22, 0x33)
    }

    data class GroupScanResult(
        val groupIndex: Int,        // 0-F
        val groupPrefix: String,    // "D0"-"DF"
        val isActive: Boolean,
        val description: String
    )

    /**
     * Scan all 16 DID groups (D0xx through DFxx).
     * The caller must have opened the extended diagnostic session.
     */
    suspend fun scanGroups(): List<GroupScanResult> {
        val results = mutableListOf<GroupScanResult>()

        for (groupIndex in 0..0xF) {
            val groupPrefix = "D%X".format(groupIndex)
            val reply = elm.requestUds("${PSAProtocol.UDS.READ_DATA_BY_ID}${groupPrefix}00")

            // Decided on the parsed answer: a plain text search for "7F" also matches
            // ordinary data bytes and CAN IDs.
            val isActive = when (reply) {
                is ELM327Manager.UdsReply.Positive -> true
                is ELM327Manager.UdsReply.Negative -> reply.nrc in NRC_EXISTS_BUT_LOCKED
                is ELM327Manager.UdsReply.NoResponse -> false
            }
            results.add(GroupScanResult(groupIndex, groupPrefix, isActive, getGroupDescription(groupIndex)))
        }

        Log.d(TAG, "Scan complete: ${results.count { it.isActive }} active groups out of 16")
        return results
    }

    private fun getGroupDescription(groupIndex: Int): String {
        return when (groupIndex) {
            0x4 -> "Motor (RPM, Temp, Turbo, Rampa)"
            0x5 -> "DPF/FAP, Injectoare, Aditiv"
            0x7 -> "Electric (Baterie, Alternator)"
            else -> "Grup D%X".format(groupIndex)
        }
    }
}
