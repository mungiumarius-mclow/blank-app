package com.psadiag.ui.viewmodel

import android.app.Application
import android.bluetooth.BluetoothDevice
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.psadiag.bluetooth.ELM327Manager
import com.psadiag.protocol.DTCManager
import com.psadiag.protocol.ECUIdentifier
import com.psadiag.protocol.PSAGroupScanner
import com.psadiag.service.DiagnosticService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DiagViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val MAX_LOG_LINES = 300
        private const val LIVE_REFRESH_PAUSE_MS = 200L
        private const val DEFAULT_ECU = "ECM"
    }

    // ── Managers ──
    private val elm = ELM327Manager(application.applicationContext)
    private val diagnosticService = DiagnosticService(elm)

    // ── Connection State ──
    private val _connectionState = MutableStateFlow(ELM327Manager.ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ELM327Manager.ConnectionState> = _connectionState.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow("")
    val connectedDeviceName: StateFlow<String> = _connectedDeviceName.asStateFlow()

    // ── ECU List ──
    private val _detectedECUs = MutableStateFlow<List<ELM327Manager.ECUInfo>>(emptyList())
    val detectedECUs: StateFlow<List<ELM327Manager.ECUInfo>> = _detectedECUs.asStateFlow()

    private val _selectedECU = MutableStateFlow<ELM327Manager.ECUInfo?>(null)
    val selectedECU: StateFlow<ELM327Manager.ECUInfo?> = _selectedECU.asStateFlow()

    // ── Engine Data ──
    private val _engineData = MutableStateFlow(DiagnosticService.EngineData())
    val engineData: StateFlow<DiagnosticService.EngineData> = _engineData.asStateFlow()

    private val _isLive = MutableStateFlow(false)
    val isLive: StateFlow<Boolean> = _isLive.asStateFlow()

    // ── DPF Data ──
    private val _dpfData = MutableStateFlow(DiagnosticService.DPFData())
    val dpfData: StateFlow<DiagnosticService.DPFData> = _dpfData.asStateFlow()

    // ── Injector Data ──
    private val _injectorData = MutableStateFlow(DiagnosticService.InjectorData())
    val injectorData: StateFlow<DiagnosticService.InjectorData> = _injectorData.asStateFlow()

    // ── DTC List (null = not read successfully yet) ──
    private val _dtcList = MutableStateFlow<List<DTCManager.DTC>?>(null)
    val dtcList: StateFlow<List<DTCManager.DTC>?> = _dtcList.asStateFlow()

    // ── ECU Identification ──
    private val _ecuIdentification = MutableStateFlow(ECUIdentifier.ECUIdentification())
    val ecuIdentification: StateFlow<ECUIdentifier.ECUIdentification> = _ecuIdentification.asStateFlow()

    // ── DID Groups ──
    private val _didGroups = MutableStateFlow<List<PSAGroupScanner.GroupScanResult>>(emptyList())
    val didGroups: StateFlow<List<PSAGroupScanner.GroupScanResult>> = _didGroups.asStateFlow()

    // ── Communication probe report (null = not run) ──
    private val _probeReport = MutableStateFlow<String?>(null)
    val probeReport: StateFlow<String?> = _probeReport.asStateFlow()

    // ── Logs ──
    private val _logMessages = MutableStateFlow<List<String>>(emptyList())
    val logMessages: StateFlow<List<String>> = _logMessages.asStateFlow()

    // ── Loading / Error ──
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    @Volatile
    private var liveDataJob: Job? = null
    private var runningOps = 0          // main thread only
    @Volatile
    private var userDisconnected = false

    init {
        // Both listeners are invoked from IO threads: only thread-safe operations here.
        elm.setOnStateChanged { state ->
            val previous = _connectionState.value
            _connectionState.value = state
            _connectedDeviceName.value = elm.connectedDeviceName

            if (previous == ELM327Manager.ConnectionState.READY &&
                state == ELM327Manager.ConnectionState.DISCONNECTED && !userDisconnected
            ) {
                // The link dropped by itself: tell the user instead of leaving dead screens
                liveDataJob?.cancel()
                _isLive.value = false
                _detectedECUs.value = emptyList()
                _selectedECU.value = null
                _errorMessage.value = elm.lastError.ifEmpty { "Conexiunea s-a pierdut" }
            }
        }
        elm.setOnLog { msg ->
            _logMessages.update { logs ->
                if (logs.size >= MAX_LOG_LINES) logs.drop(logs.size - MAX_LOG_LINES + 1) + msg else logs + msg
            }
        }
    }

    /**
     * Run one diagnostic operation: loading indicator, error reporting and
     * keeping the selected ECU in sync with what the adapter is really pointed at.
     */
    private fun launchOp(errorPrefix: String, block: suspend () -> Unit): Job = viewModelScope.launch {
        runningOps++
        _isLoading.value = true
        _errorMessage.value = null
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _errorMessage.value = "$errorPrefix: ${e.message}"
        } finally {
            runningOps--
            _isLoading.value = runningOps > 0
            syncSelectedECU()
        }
    }

    private fun syncSelectedECU() {
        if (elm.isConnected) _selectedECU.value = elm.currentECU
    }

    /** DTC / identification / scan work on the ECU the user selected, not always on the engine. */
    private fun selectedEcuCode(): String = _selectedECU.value?.code ?: DEFAULT_ECU

    // ═══════════════════════════════════════════════════════
    // BLUETOOTH
    // ═══════════════════════════════════════════════════════

    val isBluetoothEnabled: Boolean get() = elm.isBluetoothEnabled

    fun getPairedDevices(): List<BluetoothDevice> = elm.getPairedDevices()

    fun connect(device: BluetoothDevice) {
        if (_isLoading.value) return
        userDisconnected = false
        launchOp("Conectare esuata") {
            clearResults()
            diagnosticService.reset()
            if (elm.connect(device)) {
                _detectedECUs.value = elm.detectedECUs
                _selectedECU.value = elm.currentECU
                diagnosticService.testerPresent.start(viewModelScope)
            } else {
                throw IllegalStateException(elm.lastError.ifEmpty { "adaptorul nu raspunde" })
            }
        }
    }

    fun disconnect() {
        userDisconnected = true
        stopLiveData()
        diagnosticService.testerPresent.stop()
        elm.disconnect()
        diagnosticService.reset()
        _detectedECUs.value = emptyList()
        _selectedECU.value = null
        clearResults()
    }

    private fun clearResults() {
        _engineData.value = DiagnosticService.EngineData()
        _dpfData.value = DiagnosticService.DPFData()
        _injectorData.value = DiagnosticService.InjectorData()
        _dtcList.value = null
        _ecuIdentification.value = ECUIdentifier.ECUIdentification()
        _didGroups.value = emptyList()
        _probeReport.value = null
    }

    // ═══════════════════════════════════════════════════════
    // ECU SELECTION
    // ═══════════════════════════════════════════════════════

    fun selectECU(ecu: ELM327Manager.ECUInfo) {
        if (ecu.code == _selectedECU.value?.code) return
        launchOp("Selectare ECU") {
            if (!elm.selectECU(ecu.txAddress, ecu.rxAddress)) {
                throw IllegalStateException("nu s-a putut selecta ${ecu.code}")
            }
            // Results on screen belong to the previous ECU
            _dtcList.value = null
            _ecuIdentification.value = ECUIdentifier.ECUIdentification()
            _didGroups.value = emptyList()
        }
    }

    // ═══════════════════════════════════════════════════════
    // ENGINE DATA (LIVE)
    // ═══════════════════════════════════════════════════════

    fun startLiveData() {
        if (liveDataJob?.isActive == true) return
        _errorMessage.value = null
        liveDataJob = viewModelScope.launch {
            _isLive.value = true
            try {
                while (isActive && elm.isConnected) {
                    try {
                        val data = diagnosticService.readEngineData()
                        _engineData.value = data
                        _errorMessage.value =
                            if (data.hasAnyValue) null else "ECU-ul motor nu livreaza date live"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _errorMessage.value = "Eroare citire date: ${e.message}"
                        delay(1000)
                    }
                    // One cycle is ~10 requests; a short pause keeps the UI and TesterPresent breathing
                    delay(LIVE_REFRESH_PAUSE_MS)
                }
            } finally {
                _isLive.value = false
                syncSelectedECU()
            }
        }
    }

    fun stopLiveData() {
        liveDataJob?.cancel()
        liveDataJob = null
        _isLive.value = false
    }

    // ═══════════════════════════════════════════════════════
    // DPF / INJECTORS
    // ═══════════════════════════════════════════════════════

    fun readDPFData() = launchOp("Eroare citire DPF") {
        _dpfData.value = diagnosticService.readDPFData()
    }

    fun readInjectorData() = launchOp("Eroare citire injectoare") {
        _injectorData.value = diagnosticService.readInjectorData()
    }

    // ═══════════════════════════════════════════════════════
    // DTC
    // ═══════════════════════════════════════════════════════

    fun readDTCs() = launchOp("Eroare citire DTC") {
        _dtcList.value = null
        _dtcList.value = diagnosticService.readDTCs(selectedEcuCode())
    }

    fun clearDTCs() = launchOp("Eroare stergere DTC") {
        val ecu = selectedEcuCode()
        if (!diagnosticService.clearDTCs(ecu)) {
            throw IllegalStateException("ECU-ul nu a confirmat stergerea")
        }
        // Read back instead of assuming: faults that are still present come straight back
        _dtcList.value = diagnosticService.readDTCs(ecu)
    }

    // ═══════════════════════════════════════════════════════
    // ECU IDENTIFICATION / DID GROUPS
    // ═══════════════════════════════════════════════════════

    fun identifyECU() = launchOp("Eroare identificare ECU") {
        _ecuIdentification.value = diagnosticService.identifyECU(selectedEcuCode())
    }

    fun scanDIDGroups() = launchOp("Eroare scanare grupuri") {
        _didGroups.value = diagnosticService.scanDIDGroups(selectedEcuCode())
    }

    fun runCommunicationProbe() = launchOp("Eroare test comunicare") {
        stopLiveData()
        _probeReport.value = diagnosticService.runCommunicationProbe()
    }

    // ═══════════════════════════════════════════════════════
    // UTILS
    // ═══════════════════════════════════════════════════════

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearLogs() {
        _logMessages.value = emptyList()
    }

    override fun onCleared() {
        super.onCleared()
        disconnect()
    }
}
