package com.psadiag.protocol

/**
 * PSA engine ECU DID catalog with units and decoding.
 *
 * Source: the EDC17C60 (1.6 BlueHDi, UDS) definitions in the open-source PSA-RE project
 * (diag/AEE2004.ev/CMM/EDC17C60/dids). Values are big-endian; "s16" is two's complement.
 *
 * NOT yet confirmed on the test car: a Continental SID807 may use different identifiers
 * or KWP2000 local identifiers (21xx) instead. A DID the ECU rejects is shown as missing.
 */
object PSARealDIDs {

    data class DIDDefinition(
        val did: String,
        val name: String,
        val unit: String,
        val group: String,
        val dataLength: Int = 2,   // Expected data bytes
        val decode: (List<Int>) -> Double  // Decoding function: takes raw bytes, returns value
    )

    private fun u16(b: List<Int>): Int = b[0] * 256 + b[1]
    private fun s16(b: List<Int>): Int = u16(b).let { if (it > 32767) it - 65536 else it }

    private fun unsigned(did: String, name: String, unit: String, group: String, factor: Double, offset: Double = 0.0) =
        DIDDefinition(did, name, unit, group, 2) { if (it.size >= 2) u16(it) * factor + offset else Double.NaN }

    private fun signed(did: String, name: String, unit: String, group: String, factor: Double, offset: Double = 0.0) =
        DIDDefinition(did, name, unit, group, 2) { if (it.size >= 2) s16(it) * factor + offset else Double.NaN }

    private fun byte(did: String, name: String, unit: String, group: String) =
        DIDDefinition(did, name, unit, group, 1) { if (it.isNotEmpty()) it[0].toDouble() else Double.NaN }

    // ── Motor DIDs (D4xx, D78A) ──
    val ENGINE_DIDS = listOf(
        unsigned("D400", "RPM Motor", "rpm", "Motor", 1.0),
        unsigned("D402", "Viteza Vehicul", "km/h", "Motor", 0.0078125),
        signed("D415", "Temperatura Apa", "°C", "Motor", 0.1, -273.14),
        signed("D446", "Presiune Rampa Combustibil", "bar", "Motor", 0.1),
        unsigned("D466", "Pozitie Pedala Acceleratie", "%", "Motor", 0.0078125),
        unsigned("D47D", "Temperatura Ulei", "°C", "Motor", 0.0625, -50.0),
        signed("D47E", "Presiune Turbo Masurata", "bar", "Motor", 0.001),
        signed("D47F", "Temperatura Aer Admisie Turbo", "°C", "Motor", 0.1, -273.14),
        signed("D4D2", "Cuplu Motor", "N·m", "Motor", 0.0625),
        unsigned("D78A", "Tensiune Baterie", "V", "Motor", 0.0078125)
    )

    // ── Injector flow corrections (dimensionless coefficient, raw / 32768) ──
    val INJECTOR_DIDS = listOf(
        unsigned("D546", "Corectie Debit Injector Cil. 1", "", "Injectoare", 1.0 / 32768.0),
        unsigned("D547", "Corectie Debit Injector Cil. 2", "", "Injectoare", 1.0 / 32768.0),
        unsigned("D548", "Corectie Debit Injector Cil. 3", "", "Injectoare", 1.0 / 32768.0),
        unsigned("D549", "Corectie Debit Injector Cil. 4", "", "Injectoare", 1.0 / 32768.0)
    )

    // ── DPF/FAP DIDs (D5xx) ──
    val DPF_DIDS = listOf(
        unsigned("D519", "Distanta de la Ultima Regenerare", "km", "DPF", 0.0625),
        signed("D520", "Presiune Diferentiala DPF", "mbar", "DPF", 1.0),
        byte("D521", "Status Regenerare DPF", "", "DPF"),
        unsigned("D525", "Distanta Medie Ultimele 10 Regenerari", "km", "DPF", 0.0625),
        unsigned("D526", "Masa Totala Funingine DPF", "g", "DPF", 0.0078125),
        signed("D52E", "Temperatura Gaze Amonte Catalizator", "°C", "DPF", 0.1, -273.14),
        unsigned("D52F", "Colmatare DPF cu Cenusa", "%", "DPF", 0.09765625),
        unsigned("D54A", "Incarcare Funingine DPF", "g/l", "DPF", 0.0009765625),
        signed("D555", "Temperatura Gaze Aval Catalizator", "°C", "DPF", 0.1, -273.14),
        unsigned("D56C", "Cantitate Aditiv in Rezervor", "mL", "DPF", 0.1)
    )

    // ── All DIDs combined ──
    val ALL_DIDS = ENGINE_DIDS + INJECTOR_DIDS + DPF_DIDS

    private val BY_DID = ALL_DIDS.associateBy { it.did }

    /**
     * Find DID definition by DID code.
     */
    fun findDID(did: String): DIDDefinition? = BY_DID[did.uppercase()]

    /**
     * Get all DIDs for a specific group prefix.
     */
    fun getDIDsForGroup(groupPrefix: String): List<DIDDefinition> {
        return ALL_DIDS.filter { it.did.startsWith(groupPrefix, ignoreCase = true) }
    }

    /**
     * Get DPF regeneration status description (DID D521).
     */
    fun getDPFRegenStatus(statusByte: Int): String {
        return when (statusByte) {
            0 -> "Nesolicitata"
            1 -> "Solicitata"
            else -> "Stare $statusByte"
        }
    }
}
