package com.psadiag.protocol

import android.util.Log
import com.psadiag.bluetooth.ELM327Manager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Maintains the UDS extended diagnostic session by sending TesterPresent (3E00).
 * Without this, the ECU reverts to default session after ~5 seconds of silence.
 *
 * Any request resets the ECU's session timer, so TesterPresent is only sent when
 * the bus has been idle — during live data it would just steal time from real reads.
 */
class TesterPresentManager(private val elm: ELM327Manager) {

    companion object {
        private const val TAG = "TesterPresent"
        private const val IDLE_BEFORE_SEND_MS = 2000L
        private const val CHECK_INTERVAL_MS = 500L
    }

    private var job: Job? = null

    /**
     * Start keeping the session alive.
     */
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return

        job = scope.launch {
            Log.d(TAG, "TesterPresent started")
            while (isActive && elm.isConnected) {
                try {
                    if (elm.msSinceLastEcuResponse() >= IDLE_BEFORE_SEND_MS) {
                        elm.requestUds(PSAProtocol.UDS.TESTER_PRESENT)
                        // Whether it answered or not, wait a full period before the next one
                        delay(IDLE_BEFORE_SEND_MS)
                        continue
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "TesterPresent error: ${e.message}")
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    /**
     * Stop sending TesterPresent.
     */
    fun stop() {
        job?.cancel()
        job = null
    }
}
