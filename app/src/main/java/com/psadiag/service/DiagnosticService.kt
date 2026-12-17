package com.psadiag.service

import com.psadiag.bluetooth.ELM327Manager
import com.psadiag.protocol.DTCManager
import com.psadiag.protocol.DiagnosticException
import com.psadiag.protocol.ECUIdentifier
import com.psadiag.protocol.PSAGroupDIDReader
import com.psadiag.protocol.PSAGroupDIDReader.DidResult
import com.psadiag.protocol.PSAGroupScanner
import com.psadiag.protocol.PSAProtocol
import com.psadiag.protocol.PSARealDIDs
import com.psadiag.protocol.TesterPresentManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Main diagnostic service — orchestrates all ECU communication.
 * Uses ELM327Manager (which handles the broadcast addressing automatically).
 *
 * A value the ECU did not deliver is reported as null, never as 0: "0 V" and
 * "no answer" are different things and the UI must be able to tell them apart.
 */
class DiagnosticService(private val elm: ELM327Manager) {

    companion object {
        /** The ECU drops the extended session after ~5 s of silence; stay well inside that. */
        private const val SESSION_ALIVE_MS = 4000L

        // "This DID does not exist on this ECU" — no point asking again
        private const val NRC_SERVICE_NOT_SUPPORTED = 0x11
        private const val NRC_SUBFUNCTION_NOT_SUPPORTED = 0x12
        private const val NRC_REQUEST_OUT_OF_RANGE = 0x31
        // "Not in this session" — the extended session was lost
        private const val NRC_SUBFUNCTION_NOT_IN_SESSION = 0x7E
        private const val NRC_SERVICE_NOT_IN_SESSION = 0x7F
    }

    val testerPresent = TesterPresentManager(elm)
    private val ecuIdentifier = ECUIdentifier(elm)
    private val groupScanner = PSAGroupScanner(elm)
    private val didReader = PSAGroupDIDReader(elm)
    private val dtcManager = DTCManager(elm)

    /** RX address of the ECU whose extended session we opened and saw confirmed. */
    @Volatile
    private var sessionRx: String? = null

    /** "rx:DID" entries the ECU reported as non-existent; skipped on later reads. */
    private val unsupportedDIDs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ── Data classes for results (null = not delivered by the ECU) ──
    data class EngineData(
        val rpm: Double? = null,
        val coolantTemp: Double? = null,
        val oilTemp: Double? = null,
        val boostPressure: Double? = null,
        val acceleratorPedal: Double? = null,
        val engineTorque: Double? = null,
        val vehicleSpeed: Double? = null,
        val intakeAirTemp: Double? = null,
        val batteryVoltage: Double? = null,
        val fuelRailPressure: Double? = null
    ) {
        val hasAnyValue: Boolean
            get() = listOf(
                rpm, coolantTemp, oilTemp, boostPressure, acceleratorPedal,
                engineTorque, vehicleSpeed, intakeAirTemp, batteryVoltage, fuelRailPressure
            ).any { it != null }
    }

    data class DPFData(
        val sootLoading: Double? = null,          // g/l
        val sootMass: Double? = null,             // g
        val ashClogging: Double? = null,          // %
        val tempUpstream: Double? = null,         // °C, exhaust gas before the catalyst
        val tempDownstream: Double? = null,       // °C, exhaust gas after the catalyst
        val differentialPressure: Double? = null, // mbar
        val kmSinceRegen: Double? = null,
        val avgKmBetweenRegens: Double? = null,
        val additiveQuantity: Double? = null,     // mL
        val regenStatus: String? = null
    ) {
        val hasAnyValue: Boolean
            get() = listOf(
                sootLoading, sootMass, ashClogging, tempUpstream, tempDownstream,
                differentialPressure, kmSinceRegen, avgKmBetweenRegens, additiveQuantity
            ).any { it != null } || regenStatus != null
    }

    data class InjectorData(
        // One flow-correction coefficient per cylinder; null = not delivered for that cylinder
        val corrections: List<Double?> = emptyList()
    )

    /** Forget everything learned about the previous connection. */
    fun reset() {
        sessionRx = null
        unsupportedDIDs.clear()
    }

    // ═══════════════════════════════════════════════════════
    // ENGINE DATA
    // ═══════════════════════════════════════════════════════

    /**
     * Read engine data from ECM. Called in a loop for live data, so it does the
     * minimum on the bus: ECU selection and session opening are skipped when
     * already in place, and DIDs the ECU does not have are not asked for again.
     */
    suspend fun readEngineData(): EngineData {
        prepare("ECM")
        return EngineData(
            rpm = readDIDValue(PSAProtocol.DIDs.ENGINE_RPM),
            coolantTemp = readDIDValue(PSAProtocol.DIDs.COOLANT_TEMP),
            oilTemp = readDIDValue(PSAProtocol.DIDs.OIL_TEMP),
            boostPressure = readDIDValue(PSAProtocol.DIDs.BOOST_PRESSURE),
            acceleratorPedal = readDIDValue(PSAProtocol.DIDs.ACCELERATOR_PEDAL),
            engineTorque = readDIDValue(PSAProtocol.DIDs.ENGINE_TORQUE),
            vehicleSpeed = readDIDValue(PSAProtocol.DIDs.VEHICLE_SPEED),
            intakeAirTemp = readDIDValue(PSAProtocol.DIDs.INTAKE_AIR_TEMP),
            batteryVoltage = readDIDValue(PSAProtocol.DIDs.BATTERY_VOLTAGE),
            fuelRailPressure = readDIDValue(PSAProtocol.DIDs.FUEL_RAIL_PRESSURE)
        )
    }

    // ═══════════════════════════════════════════════════════
    // DPF DATA
    // ═══════════════════════════════════════════════════════

    /**
     * Read DPF/FAP data from ECM.
     */
    suspend fun readDPFData(): DPFData {
        prepare("ECM")
        val data = DPFData(
            sootLoading = readDIDValue(PSAProtocol.DIDs.DPF_SOOT_LOADING),
            sootMass = readDIDValue(PSAProtocol.DIDs.DPF_SOOT_MASS),
            ashClogging = readDIDValue(PSAProtocol.DIDs.DPF_ASH_CLOGGING),
            tempUpstream = readDIDValue(PSAProtocol.DIDs.EXHAUST_TEMP_UPSTREAM),
            tempDownstream = readDIDValue(PSAProtocol.DIDs.EXHAUST_TEMP_DOWNSTREAM),
            differentialPressure = readDIDValue(PSAProtocol.DIDs.DPF_DIFFERENTIAL_PRESSURE),
            kmSinceRegen = readDIDValue(PSAProtocol.DIDs.DPF_KM_SINCE_REGEN),
            avgKmBetweenRegens = readDIDValue(PSAProtocol.DIDs.DPF_AVG_KM_BETWEEN_REGENS),
            additiveQuantity = readDIDValue(PSAProtocol.DIDs.ADDITIVE_QUANTITY),
            regenStatus = readDIDValue(PSAProtocol.DIDs.DPF_REGEN_STATUS)?.let {
                PSARealDIDs.getDPFRegenStatus(it.toInt())
            }
        )
        if (!data.hasAnyValue) {
            throw DiagnosticException("ECU-ul motor nu a livrat nicio valoare DPF")
        }
        return data
    }

    // ═══════════════════════════════════════════════════════
    // INJECTOR DATA
    // ═══════════════════════════════════════════════════════

    /**
     * Read the injector flow corrections, one DID per cylinder (D546-D549).
     */
    suspend fun readInjectorData(): InjectorData {
        prepare("ECM")
        val corrections = PSAProtocol.DIDs.INJECTOR_CORRECTIONS.map { readDIDValue(it) }
        if (corrections.all { it == null }) {
            throw DiagnosticException("ECU-ul motor nu a livrat corectiile injectoarelor")
        }
        return InjectorData(corrections = corrections)
    }

    // ═══════════════════════════════════════════════════════
    // DTC OPERATIONS
    // ═══════════════════════════════════════════════════════

    /**
     * Read DTCs from specified ECU.
     */
    suspend fun readDTCs(ecuCode: String): List<DTCManager.DTC> {
        prepare(ecuCode)
        return dtcManager.readDTCs()
    }

    /**
     * Clear DTCs on specified ECU.
     */
    suspend fun clearDTCs(ecuCode: String): Boolean {
        prepare(ecuCode)
        return dtcManager.clearDTCs()
    }

    // ═══════════════════════════════════════════════════════
    // ECU IDENTIFICATION
    // ═══════════════════════════════════════════════════════

    /**
     * Identify an ECU and get its part number/calibration.
     */
    suspend fun identifyECU(ecuCode: String): ECUIdentifier.ECUIdentification {
        val sessionOpen = prepare(ecuCode)
        val id = ecuIdentifier.identify()
        if (!id.hasData && !sessionOpen) {
            throw DiagnosticException("ECU-ul $ecuCode nu raspunde")
        }
        return id
    }

    // ═══════════════════════════════════════════════════════
    // GROUP SCANNING
    // ═══════════════════════════════════════════════════════

    /**
     * Scan for active DID groups on the given ECU.
     */
    suspend fun scanDIDGroups(ecuCode: String): List<PSAGroupScanner.GroupScanResult> {
        prepare(ecuCode)
        return groupScanner.scanGroups()
    }

    // ═══════════════════════════════════════════════════════
    // COMMUNICATION PROBE
    // ═══════════════════════════════════════════════════════

    /**
     * Test every addressing / protocol combination on the car and return a text report.
     */
    suspend fun runCommunicationProbe(): String {
        try {
            return elm.runCommunicationProbe()
        } finally {
            // Sessions were opened and closed behind our back
            sessionRx = null
        }
    }

    // ═══════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════

    /**
     * Select the ECU and make sure its extended diagnostic session is open.
     * @return true if the session is confirmed open
     * @throws DiagnosticException if the ECU cannot be selected at all
     */
    private suspend fun prepare(ecuCode: String): Boolean {
        if (!elm.selectECU(ecuCode)) {
            throw DiagnosticException("ECU-ul $ecuCode nu poate fi selectat")
        }
        val rx = elm.currentECU?.rxAddress

        // TesterPresent keeps an open session alive, so 1003 is not repeated on every read
        if (sessionRx == rx && elm.msSinceLastEcuResponse() < SESSION_ALIVE_MS) return true

        val opened = elm.requestUds(PSAProtocol.UDS.EXTENDED_SESSION) is ELM327Manager.UdsReply.Positive
        sessionRx = if (opened) rx else null
        return opened
    }

    /**
     * Read a single DID and return its decoded numeric value, or null if not delivered.
     */
    private suspend fun readDIDValue(did: String): Double? {
        val rx = elm.currentECU?.rxAddress
        val key = "$rx:$did"
        if (key in unsupportedDIDs) return null

        return when (val result = didReader.readDID(did)) {
            is DidResult.Value -> result.value.value
            is DidResult.NoResponse -> null
            is DidResult.Rejected -> {
                when (result.nrc) {
                    NRC_SERVICE_NOT_IN_SESSION, NRC_SUBFUNCTION_NOT_IN_SESSION -> sessionRx = null
                    NRC_SERVICE_NOT_SUPPORTED, NRC_SUBFUNCTION_NOT_SUPPORTED, NRC_REQUEST_OUT_OF_RANGE ->
                        // Only trust "does not exist" once the extended session is confirmed:
                        // in the default session some ECUs answer the same way for valid DIDs.
                        if (sessionRx == rx) unsupportedDIDs.add(key)
                }
                null
            }
        }
    }
}
