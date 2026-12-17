package com.psadiag.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.psadiag.protocol.ElmResponseParser
import com.psadiag.protocol.PSAProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Core ELM327 communication manager.
 *
 * CRITICAL: Clone ELM327 v1.5 (PIC18F25K80) do NOT support physical CAN addressing.
 * Any ATSH with a physical address (7E0, 7E1, 765...) returns NO DATA.
 * Only ATSH7DF (broadcast) works.
 *
 * Solution: every ECU selection (and any ATSH with a physical address, wherever it
 * comes from) is converted to:
 *   ATCRA{rxAddr}   - filter responses from target ECU only
 *   ATFCSH{txAddr}  - flow control header = physical address
 *   ATSH7DF         - transmit on broadcast (the only one that works on clones)
 *
 * Rules that must keep holding:
 *   - ATZ only once, right after the Bluetooth connection, never on an active CAN bus.
 *   - ATH1 / ATS1 stay on: response parsing depends on them.
 */
class ELM327Manager(private val context: Context) {

    companion object {
        private const val TAG = "ELM327Manager"
        private val SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val READ_TIMEOUT_MS = 2500L
        private const val SLOW_TIMEOUT_MS = 6000L       // ATZ, first bus access
        private const val PROMPT_CHAR = '>'
        private const val NOT_CONNECTED = "ERROR: Not connected"
        private const val MAX_SILENT_TIMEOUTS = 4
    }

    // ── Connection state ──
    enum class ConnectionState {
        DISCONNECTED, CONNECTING, CONNECTED, INITIALIZING, READY, ERROR
    }

    data class ECUInfo(
        val code: String,
        val name: String,
        val txAddress: String,
        val rxAddress: String,
        var partNumber: String = "",
        var calibration: String = ""
    )

    /** Result of one UDS request to the currently selected ECU. */
    sealed class UdsReply {
        /** [data] starts with the positive response SID (request SID + 0x40). */
        data class Positive(val data: List<Int>, val complete: Boolean) : UdsReply()
        data class Negative(val nrc: Int) : UdsReply()
        object NoResponse : UdsReply()
    }

    // ── State ──
    @Volatile
    var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set
    @Volatile
    var connectedDeviceName: String = ""
        private set
    @Volatile
    var elmVersion: String = ""
        private set
    @Volatile
    var detectedECUs: List<ECUInfo> = emptyList()
        private set
    var isCloneAdapter: Boolean = true  // Assume clone until proven otherwise
        private set
    @Volatile
    var currentECU: ECUInfo? = null
        private set
    /** Human readable reason for the last connection failure (Romanian, shown in UI). */
    @Volatile
    var lastError: String = ""
        private set

    private var onStateChanged: ((ConnectionState) -> Unit)? = null
    private var onLog: ((String) -> Unit)? = null

    // ── Bluetooth ──
    private val bluetoothManager by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }
    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        bluetoothManager?.adapter
    }
    @Volatile
    private var socket: BluetoothSocket? = null
    @Volatile
    private var inputStream: InputStream? = null
    @Volatile
    private var outputStream: OutputStream? = null

    // ── Mutex for serial access ──
    private val commandMutex = Mutex()

    // ── Current ECU filter state ──
    @Volatile
    private var currentRxFilter: String = ""
    @Volatile
    private var currentFCHeader: String = ""
    @Volatile
    private var lastEcuResponseAt: Long = 0L
    private var silentTimeouts = 0

    fun setOnStateChanged(listener: (ConnectionState) -> Unit) {
        onStateChanged = listener
    }

    fun setOnLog(listener: (String) -> Unit) {
        onLog = listener
    }

    private fun setState(state: ConnectionState) {
        connectionState = state
        onStateChanged?.invoke(state)
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        onLog?.invoke(msg)
    }

    /** Milliseconds since the selected ECU last answered anything (keeps the UDS session alive). */
    fun msSinceLastEcuResponse(): Long =
        if (lastEcuResponseAt == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - lastEcuResponseAt

    // ═══════════════════════════════════════════════════════
    // BLUETOOTH CONNECTION
    // ═══════════════════════════════════════════════════════

    val isBluetoothEnabled: Boolean
        get() = try {
            bluetoothAdapter?.isEnabled == true
        } catch (e: SecurityException) {
            false
        }

    /** Paired devices, or an empty list if the Bluetooth permission is not granted yet. */
    @SuppressLint("MissingPermission")
    fun getPairedDevices(): List<BluetoothDevice> {
        return try {
            bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice): Boolean = withContext(Dispatchers.IO) {
        closeSocket()
        resetEcuState()
        lastError = ""
        try {
            setState(ConnectionState.CONNECTING)
            val name = device.name ?: device.address
            log("Connecting to $name (${device.address})...")

            try {
                bluetoothAdapter?.cancelDiscovery()
            } catch (e: SecurityException) {
                // BLUETOOTH_SCAN not granted: discovery is not ours to cancel, carry on
            }

            val s = openSocket(device)
            socket = s
            inputStream = s.inputStream
            outputStream = s.outputStream

            connectedDeviceName = name
            setState(ConnectionState.CONNECTED)
            log("Bluetooth connected to $name")

            if (initializeELM327()) {
                setState(ConnectionState.READY)
                log("ELM327 ready")
                true
            } else {
                log("ELM327 initialization failed")
                if (lastError.isEmpty()) lastError = "Initializarea ELM327 a esuat"
                closeSocket()
                setState(ConnectionState.ERROR)
                false
            }
        } catch (e: IOException) {
            log("Connection failed: ${e.message}")
            lastError = "Conexiunea Bluetooth a esuat (adaptor oprit sau in afara razei)"
            closeSocket()
            setState(ConnectionState.ERROR)
            false
        } catch (e: SecurityException) {
            log("Bluetooth permission missing: ${e.message}")
            lastError = "Permisiunea Bluetooth nu este acordata"
            closeSocket()
            setState(ConnectionState.ERROR)
            false
        }
    }

    /** Secure RFCOMM first; many clone adapters only accept the insecure variant. */
    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice): BluetoothSocket {
        val secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
        try {
            secure.connect()
            return secure
        } catch (e: IOException) {
            log("Secure RFCOMM failed (${e.message}), trying insecure...")
            try {
                secure.close()
            } catch (ignored: IOException) {
            }
        }
        val insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        try {
            insecure.connect()
            return insecure
        } catch (e: IOException) {
            try {
                insecure.close()
            } catch (ignored: IOException) {
            }
            throw e
        }
    }

    fun disconnect() {
        closeSocket()
        resetEcuState()
        connectedDeviceName = ""
        setState(ConnectionState.DISCONNECTED)
    }

    private fun closeSocket() {
        try {
            inputStream?.close()
        } catch (ignored: IOException) {
        }
        try {
            outputStream?.close()
        } catch (ignored: IOException) {
        }
        try {
            socket?.close()
        } catch (ignored: IOException) {
        }
        inputStream = null
        outputStream = null
        socket = null
    }

    private fun resetEcuState() {
        currentRxFilter = ""
        currentFCHeader = ""
        currentECU = null
        detectedECUs = emptyList()
        lastEcuResponseAt = 0L
        silentTimeouts = 0
    }

    /** The link died underneath us (adapter unplugged, out of range, ignition off). */
    private fun handleConnectionLost(reason: String?) {
        if (socket == null) return
        log("Connection lost: $reason")
        val wasReady = connectionState == ConnectionState.READY
        closeSocket()
        resetEcuState()
        if (wasReady) {
            lastError = "Conexiunea cu adaptorul s-a pierdut"
            connectedDeviceName = ""
            setState(ConnectionState.DISCONNECTED)
        }
    }

    val isConnected: Boolean
        get() = socket?.isConnected == true && connectionState == ConnectionState.READY

    // ═══════════════════════════════════════════════════════
    // ELM327 INITIALIZATION
    // ═══════════════════════════════════════════════════════

    private suspend fun initializeELM327(): Boolean {
        setState(ConnectionState.INITIALIZING)

        // Reset ELM327 (ONLY at startup, never after CAN is active)
        val resetResponse = sendRawDirect("ATZ", SLOW_TIMEOUT_MS)
        if (resetResponse.startsWith("ERROR")) {
            lastError = "Adaptorul nu raspunde"
            return false
        }
        elmVersion = resetResponse.lines().find { it.contains("ELM327") } ?: "Unknown"
        log("ELM327 version: $elmVersion")
        delay(300)

        // Core initialization — MUST keep ATH1/ATS1
        val initCommands = listOf(
            PSAProtocol.AT.ECHO_OFF,          // ATE0
            PSAProtocol.AT.LINEFEED_OFF,       // ATL0
            PSAProtocol.AT.HEADERS_ON,         // ATH1 — CRITICAL: never switch off
            PSAProtocol.AT.SPACES_ON,          // ATS1 — CRITICAL: never switch off
            PSAProtocol.AT.PROTOCOL_CAN_500K_11BIT,  // ATSP6
            PSAProtocol.AT.SET_TIMEOUT,        // ATST64
            PSAProtocol.AT.ADAPTIVE_TIMING_ON  // ATAT1
        )
        for (cmd in initCommands) {
            if (!at(cmd)) log("WARNING: $cmd not acknowledged")
        }

        if (socket == null) {
            lastError = "Adaptorul nu raspunde"
            return false
        }

        // Detect ECUs, then switch to FAPlite mode for clone adapter compatibility
        if (!detectECUs()) {
            lastError = "Niciun ECU nu raspunde. Verificati ca este pus contactul."
            return false
        }
        switchToFAPliteMode()
        return true
    }

    /**
     * Find the ECUs on the bus.
     *
     * Step 1: OBD2 0100 on broadcast, ECUs identified by the response headers.
     * Step 2: every known ECU that did not show up is probed directly with TesterPresent.
     *
     * Step 2 is what keeps the ECU list stable: TCM and BSI do not reliably answer
     * OBD2 0100, so relying on step 1 alone made them appear and disappear between
     * connections.
     */
    private suspend fun detectECUs(): Boolean {
        log("Detecting ECUs...")
        val found = LinkedHashMap<String, ECUInfo>()

        for (attempt in 1..3) {
            val response = sendRawDirect(PSAProtocol.OBD2.SUPPORTED_PIDS, SLOW_TIMEOUT_MS)
            for (msg in ElmResponseParser.parseMessages(response)) {
                val matched = PSAProtocol.ECU.ALL.find { it.rxAddress == msg.source } ?: continue
                found[matched.rxAddress] = ECUInfo(matched.code, matched.name, matched.txAddress, matched.rxAddress)
            }
            if (found.isNotEmpty() || socket == null) break
            log("0100: no ECU answered (attempt $attempt/3)")
            delay(400)
        }

        for (ecu in PSAProtocol.ECU.ALL) {
            if (found.containsKey(ecu.rxAddress) || socket == null) continue
            if (probeECU(ecu)) {
                found[ecu.rxAddress] = ECUInfo(ecu.code, ecu.name, ecu.txAddress, ecu.rxAddress)
            }
        }
        // The probe moved the RX filter around; force a full re-apply on next selection
        currentRxFilter = ""
        currentFCHeader = ""

        // Keep a fixed order (ECM, TCM, BSI) regardless of who answered first
        detectedECUs = PSAProtocol.ECU.ALL.mapNotNull { found[it.rxAddress] }
        for (ecu in detectedECUs) {
            log("Detected ECU: ${ecu.code} (${ecu.name}) TX=${ecu.txAddress} RX=${ecu.rxAddress}")
        }
        log("Found ${detectedECUs.size} ECU(s)")
        return detectedECUs.isNotEmpty()
    }

    private suspend fun probeECU(ecu: PSAProtocol.ECUAddress): Boolean {
        if (!at(PSAProtocol.AT.setReceiveAddress(ecu.rxAddress))) return false
        val response = sendRawDirect(PSAProtocol.UDS.TESTER_PRESENT)
        return ElmResponseParser.parseMessages(response).any { it.source == ecu.rxAddress }
    }

    /**
     * Switch to FAPlite-compatible mode for clone ELM327 adapters.
     * FAPlite reference: ATCRA7E8 → ATFCSH7E0 → ATFCSD300000 → ATFCSM1,
     * then ALL communication goes through ATSH7DF (broadcast).
     */
    private suspend fun switchToFAPliteMode() {
        val defaultECU = detectedECUs.find { it.code == "ECM" } ?: detectedECUs.firstOrNull() ?: return
        log("Switching to FAPlite mode (clone-compatible broadcast)...")
        if (applyEcuFilter(defaultECU.txAddress, defaultECU.rxAddress)) {
            log("FAPlite mode active: TX=broadcast(7DF) RX-filter=${defaultECU.rxAddress} FC=${defaultECU.txAddress}")
        }
    }

    /**
     * The one place that points the adapter at an ECU. Must be called with the
     * mutex held (or during initialization). No-op if the ECU is already selected.
     */
    private suspend fun applyEcuFilter(txAddress: String, rxAddress: String): Boolean {
        val tx = txAddress.uppercase()
        val rx = rxAddress.uppercase()
        if (currentRxFilter == rx && currentFCHeader == tx) return true

        // RX filter — without it the answer drowns in frames from other ECUs
        if (!at(PSAProtocol.AT.setReceiveAddress(rx))) {
            log("ATCRA$rx failed — cannot select ECU")
            currentRxFilter = ""
            currentFCHeader = ""
            return false
        }
        // Flow control to the physical address — needed for multi-frame answers
        val fcOk = at(PSAProtocol.AT.setFlowControlHeader(tx)) and
            at(PSAProtocol.AT.FC_DATA) and
            at(PSAProtocol.AT.FC_MODE_USER)
        if (!fcOk) log("WARNING: flow control setup failed — multi-frame answers may be truncated")

        // ALWAYS transmit on broadcast (the ONLY header that works on clones)
        at(PSAProtocol.AT.SET_HEADER_BROADCAST)

        currentRxFilter = rx
        currentFCHeader = tx
        lastEcuResponseAt = 0L
        currentECU = detectedECUs.find { it.txAddress == tx }
            ?: PSAProtocol.ECU.ALL.find { it.txAddress == tx }?.let { ECUInfo(it.code, it.name, tx, rx) }
            ?: ECUInfo("UNK", "Unknown", tx, rx)
        return true
    }

    // ═══════════════════════════════════════════════════════
    // LEVEL 1: selectECU() — Explicit ECU selection
    // ═══════════════════════════════════════════════════════

    /**
     * Select an ECU for communication (ATCRA + ATFCSH + ATSH7DF, never a physical ATSH).
     */
    suspend fun selectECU(txAddress: String, rxAddress: String): Boolean = commandMutex.withLock {
        applyEcuFilter(txAddress, rxAddress)
    }

    /**
     * Select ECU by code (ECM, TCM, BSI).
     */
    suspend fun selectECU(ecuCode: String): Boolean {
        val ecu = detectedECUs.find { it.code == ecuCode }
            ?: PSAProtocol.ECU.ALL.find { it.code == ecuCode }?.let {
                ECUInfo(it.code, it.name, it.txAddress, it.rxAddress)
            }

        if (ecu == null) {
            log("Unknown ECU code: $ecuCode")
            return false
        }
        return selectECU(ecu.txAddress, ecu.rxAddress)
    }

    // ═══════════════════════════════════════════════════════
    // UDS REQUESTS
    // ═══════════════════════════════════════════════════════

    /**
     * Send one UDS request (hex, e.g. "22D41F") to the selected ECU and classify the answer.
     * "Response pending" frames are skipped, ISO-TP lengths are honoured, and only
     * answers coming from the selected ECU are accepted.
     */
    suspend fun requestUds(request: String): UdsReply = commandMutex.withLock {
        val req = request.trim().uppercase()
        val sid = req.take(2).toIntOrNull(16) ?: return@withLock UdsReply.NoResponse

        val response = sendRawDirect(req)
        val msg = ElmResponseParser.firstMessage(response, currentRxFilter)
            ?: return@withLock UdsReply.NoResponse

        lastEcuResponseAt = SystemClock.elapsedRealtime()
        if (!msg.complete) {
            log("WARNING: incomplete multi-frame answer to $req (${msg.payload.size} bytes received)")
        }
        when {
            msg.isNegative -> UdsReply.Negative(msg.payload.getOrElse(2) { 0 })
            msg.payload[0] == sid + PSAProtocol.UDS.POSITIVE_RESPONSE_OFFSET ->
                UdsReply.Positive(msg.payload, msg.complete)
            else -> {
                log("Unexpected answer to $req")
                UdsReply.NoResponse
            }
        }
    }

    // ═══════════════════════════════════════════════════════
    // COMMUNICATION PROBE
    // ═══════════════════════════════════════════════════════

    /**
     * Find out, on the real car, which addressing and which protocol each ECU answers to.
     *
     * Other open-source PSA tools (arduino-psa-diag, PSA-RE) talk to the ECUs on
     * PSA-specific physical IDs (engine 6A8/688, gearbox 6A9/689, BSI 752/652) and list
     * 7DF / 7E0-7E8 as emissions OBD only; some engine ECUs speak KWP2000 (81, 21xx)
     * rather than UDS (1003, 22xxxx). This sends a handful of harmless session-open and
     * identification requests each way and reports what came back.
     *
     * This is the ONLY place that sends a physical ATSH: it is a user-triggered test, and
     * the broadcast setup is restored afterwards. Nothing is written to any ECU.
     */
    suspend fun runCommunicationProbe(): String = commandMutex.withLock {
        val previous = currentECU
        val report = StringBuilder()
        report.appendLine("PSADiag — test comunicare")
        report.appendLine("Adaptor: $elmVersion")
        report.appendLine()

        val requests = listOf(
            "1003" to "UDS sesiune extinsa",
            "22F080" to "UDS identificare",
            "22F0FE" to "UDS identificare furnizor",
            "3E00" to "UDS tester present",
            "81" to "KWP start comunicare",
            "21FE" to "KWP identificare furnizor",
            "2180" to "KWP identificare",
            "10C0" to "KWP sesiune",
            "3E" to "KWP tester present"
        )

        // 1) What the app uses today: broadcast 7DF, answers filtered per ECU
        val targets = mutableListOf<Triple<String, String?, String>>()
        for (ecu in PSAProtocol.ECU.ALL) {
            targets.add(Triple("Broadcast 7DF, raspuns ${ecu.rxAddress} (${ecu.code})", null, ecu.rxAddress))
        }
        // 2) PSA physical addressing, as used by other projects
        targets.add(Triple("Fizic 6A8 → 688 (motor)", "6A8", "688"))
        targets.add(Triple("Fizic 6A9 → 689 (cutie)", "6A9", "689"))
        targets.add(Triple("Fizic 752 → 652 (BSI)", "752", "652"))

        val summary = mutableListOf<String>()
        var silenceDone = false
        for ((label, physicalTx, rx) in targets) {
            if (socket == null) break
            if (physicalTx != null && !silenceDone) {
                // Some ECUs ignore diagnostic requests right after OBD traffic on 7DF
                delay(4000)
                silenceDone = true
            }
            sendRawDirect(if (physicalTx != null) "ATSH$physicalTx" else PSAProtocol.AT.SET_HEADER_BROADCAST)
            sendRawDirect(PSAProtocol.AT.setReceiveAddress(rx))
            if (physicalTx != null) {
                sendRawDirect(PSAProtocol.AT.setFlowControlHeader(physicalTx))
                sendRawDirect(PSAProtocol.AT.FC_DATA)
                sendRawDirect(PSAProtocol.AT.FC_MODE_USER)
            }

            report.appendLine("== $label")
            val positive = mutableListOf<String>()
            for ((request, what) in requests) {
                val response = sendRawDirect(request)
                val msg = ElmResponseParser.firstMessage(response, rx)
                val sid = request.take(2).toInt(16)
                val verdict = when {
                    msg == null -> "fara raspuns"
                    msg.isNegative -> "refuzat (NRC %02X)".format(msg.payload.getOrElse(2) { 0 })
                    msg.payload[0] == sid + 0x40 -> {
                        positive.add(request)
                        "OK"
                    }
                    else -> "raspuns neasteptat"
                }
                report.appendLine("  $request ($what): $verdict")
                report.appendLine("      ${response.replace("\n", " | ")}")
            }
            // Leave the ECU as we found it
            if ("81" in positive) sendRawDirect("82")
            if ("1003" in positive) sendRawDirect("1001")
            summary.add("$label: " + if (positive.isEmpty()) "NIMIC" else positive.joinToString(", "))
            report.appendLine()
        }

        report.appendLine("== REZUMAT (cereri cu raspuns pozitiv)")
        summary.forEach { report.appendLine(it) }

        // Back to the clone-safe broadcast setup
        currentRxFilter = ""
        currentFCHeader = ""
        if (socket != null) {
            val restore = previous ?: detectedECUs.firstOrNull()
            if (restore != null) {
                applyEcuFilter(restore.txAddress, restore.rxAddress)
            } else {
                sendRawDirect(PSAProtocol.AT.SET_HEADER_BROADCAST)
            }
        }
        report.toString()
    }

    // ═══════════════════════════════════════════════════════
    // LEVEL 2: sendCommand() — Intercepts ATSH
    // ═══════════════════════════════════════════════════════

    /**
     * Send a command, intercepting any ATSH with a physical address and
     * converting it to ATCRA + ATFCSH + ATSH7DF.
     */
    suspend fun sendCommand(command: String): String = commandMutex.withLock {
        val cmd = command.trim().uppercase()
        if (isPhysicalATSH(cmd)) {
            return@withLock interceptATSH(cmd.removePrefix("ATSH"))
        }
        sendRawDirect(cmd)
    }

    private fun isPhysicalATSH(cmd: String) = cmd.startsWith("ATSH") && cmd != PSAProtocol.AT.SET_HEADER_BROADCAST

    private suspend fun interceptATSH(physicalTxAddr: String): String {
        log("INTERCEPTED ATSH$physicalTxAddr → broadcast mode")
        return if (applyEcuFilter(physicalTxAddr, txToRx(physicalTxAddr))) "OK" else "?"
    }

    // ═══════════════════════════════════════════════════════
    // LEVEL 3: sendRaw() — Intercepts ATSH from pre-commands
    // ═══════════════════════════════════════════════════════

    /**
     * Send raw data/command with optional pre-commands, all within one mutex
     * session. Pre-commands that contain a physical ATSH are intercepted.
     */
    suspend fun sendRaw(
        data: String,
        preCommands: List<String> = emptyList()
    ): String = commandMutex.withLock {
        for (preCmd in preCommands) {
            val cmd = preCmd.trim().uppercase()
            if (isPhysicalATSH(cmd)) {
                interceptATSH(cmd.removePrefix("ATSH"))
            } else {
                sendRawDirect(cmd)
            }
        }
        sendRawDirect(data.trim().uppercase())
    }

    /**
     * Send raw data without pre-commands. Still uses the mutex for thread safety.
     */
    suspend fun sendRawSimple(data: String): String = commandMutex.withLock {
        sendRawDirect(data.trim().uppercase())
    }

    // ═══════════════════════════════════════════════════════
    // LOW-LEVEL SERIAL COMMUNICATION
    // ═══════════════════════════════════════════════════════

    private suspend fun at(command: String): Boolean = sendRawDirect(command).contains("OK")

    /**
     * Direct serial send/receive — NO mutex, NO interception.
     * Only called from within locked contexts.
     *
     * Runs as NonCancellable: if a coroutine were cancelled between writing a command
     * and reading its answer, that answer would stay in the buffer and be read as the
     * answer to the NEXT command, shifting every following response by one.
     */
    private suspend fun sendRawDirect(command: String, timeoutMs: Long = READ_TIMEOUT_MS): String =
        withContext(NonCancellable + Dispatchers.IO) {
            val os = outputStream ?: return@withContext NOT_CONNECTED
            val ins = inputStream ?: return@withContext NOT_CONNECTED

            try {
                // Drop anything left over from a previous command that timed out
                while (ins.available() > 0) {
                    ins.skip(ins.available().toLong())
                }

                os.write("$command\r".toByteArray(Charsets.US_ASCII))
                os.flush()

                val raw = readUntilPrompt(ins, timeoutMs)
                if (raw == null) {
                    log("$command → (timeout)")
                    if (++silentTimeouts >= MAX_SILENT_TIMEOUTS) {
                        handleConnectionLost("adapter stopped answering")
                    }
                    return@withContext "ERROR: Timeout"
                }
                silentTimeouts = 0

                val cleaned = cleanResponse(raw, command)
                log("$command → ${cleaned.replace("\n", " | ")}")
                cleaned
            } catch (e: IOException) {
                handleConnectionLost(e.message)
                "ERROR: ${e.message}"
            }
        }

    /**
     * Read until the '>' prompt. Returns null if nothing at all arrived in time.
     */
    private suspend fun readUntilPrompt(ins: InputStream, timeoutMs: Long): String? {
        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs

        while (SystemClock.elapsedRealtime() < deadline) {
            val available = ins.available()
            if (available > 0) {
                val read = ins.read(buf, 0, minOf(available, buf.size))
                if (read < 0) throw IOException("Stream closed")
                for (i in 0 until read) {
                    val c = (buf[i].toInt() and 0xFF).toChar()
                    if (c == PROMPT_CHAR) return sb.toString()
                    if (c != '\u0000') sb.append(c)
                }
            } else {
                delay(5)
            }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    /**
     * Clean response: one trimmed line per frame, without echo and "SEARCHING...".
     */
    private fun cleanResponse(raw: String, sentCommand: String): String {
        return raw
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(sentCommand, ignoreCase = true) && !it.startsWith("SEARCHING") }
            .joinToString("\n")
    }

    // ═══════════════════════════════════════════════════════
    // UTILITIES
    // ═══════════════════════════════════════════════════════

    /**
     * Map TX address to expected RX address.
     * Standard OBD2: RX = TX + 8 (for 7Ex range). BSI: 765 → 76D
     */
    private fun txToRx(txAddr: String): String {
        PSAProtocol.ECU.ALL.find { it.txAddress.equals(txAddr, ignoreCase = true) }?.let { return it.rxAddress }
        val txInt = txAddr.toIntOrNull(16) ?: return PSAProtocol.ECU.ECM_RX
        return String.format("%03X", txInt + 8)
    }
}
