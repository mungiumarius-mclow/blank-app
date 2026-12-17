package com.psadiag.protocol

import com.psadiag.bluetooth.ELM327Manager

/**
 * Reads individual DIDs (UDS service 22) and decodes them with the catalog from PSARealDIDs.
 */
class PSAGroupDIDReader(private val elm: ELM327Manager) {

    data class DIDValue(
        val did: String,
        val name: String,
        val value: Double,
        val unit: String,
        val rawBytes: List<Int>,
        val formattedValue: String
    )

    sealed class DidResult {
        data class Value(val value: DIDValue) : DidResult()
        /** The ECU answered with a negative response code. */
        data class Rejected(val nrc: Int) : DidResult()
        object NoResponse : DidResult()
    }

    /**
     * Read the raw data bytes of a DID (without the 62 + DID echo).
     * Returns Rejected / NoResponse through [onFailure] semantics of [DidResult].
     */
    private suspend fun readRaw(did: String): Pair<List<Int>?, DidResult?> {
        val didInt = did.toIntOrNull(16) ?: return null to DidResult.NoResponse

        return when (val reply = elm.requestUds("${PSAProtocol.UDS.READ_DATA_BY_ID}$did")) {
            is ELM327Manager.UdsReply.Negative -> null to DidResult.Rejected(reply.nrc)
            is ELM327Manager.UdsReply.NoResponse -> null to DidResult.NoResponse
            is ELM327Manager.UdsReply.Positive -> {
                val data = reply.data
                // 62 + DID high + DID low + data. The echoed DID must match what we asked for,
                // otherwise this is a stale answer to some other request.
                if (data.size < 4 || data[1] != (didInt shr 8) || data[2] != (didInt and 0xFF)) {
                    null to DidResult.NoResponse
                } else {
                    data.drop(3) to null
                }
            }
        }
    }

    /**
     * Read a single DID and decode its value.
     */
    suspend fun readDID(did: String): DidResult {
        val (dataBytes, failure) = readRaw(did)
        if (dataBytes == null) return failure ?: DidResult.NoResponse

        val definition = PSARealDIDs.findDID(did)
        val value = definition?.decode?.invoke(dataBytes) ?: 0.0
        val name = definition?.name ?: "DID $did"
        val unit = definition?.unit ?: ""

        return DidResult.Value(
            DIDValue(
                did = did,
                name = name,
                value = value,
                unit = unit,
                rawBytes = dataBytes,
                formattedValue = formatValue(value, unit)
            )
        )
    }

    /**
     * Read injector corrections for all 4 cylinders (DID D482, multi-frame answer).
     * Returns null together with the failure if the ECU did not deliver them.
     */
    suspend fun readInjectorCorrections(): Pair<List<Double>?, DidResult?> {
        val (dataBytes, failure) = readRaw(PSAProtocol.DIDs.INJECTOR_CORRECTION)
        if (dataBytes == null) return null to (failure ?: DidResult.NoResponse)
        return PSARealDIDs.decodeInjectorCorrections(dataBytes) to null
    }

    private fun formatValue(value: Double, unit: String): String {
        return when (unit) {
            "rpm", "km", "" -> "%.0f %s".format(value, unit).trim()
            "V", "mm³" -> "%.2f %s".format(value, unit)
            else -> "%.1f %s".format(value, unit)
        }
    }
}
