package com.example.aviatorsignallab.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.example.aviatorsignallab.AviatorLabApplication
import com.example.aviatorsignallab.engine.EngineMode
import com.example.aviatorsignallab.engine.aviator.AviatorEngine
import com.example.aviatorsignallab.engine.colour.ColourPredictionEngine
import com.example.aviatorsignallab.model.TrafficItem
import com.example.aviatorsignallab.webview.NetworkEventListener
import java.io.File

/**
 * Top-level ViewModel coordinator managing two strictly isolated engines:
 *  - [aviatorEngine] (Spribe Aviator crash telemetry & pre-crash signal analysis)
 *  - [colourEngine]  (WinGo Colour / Size / Digit prediction & live audit)
 *
 * Only the currently selected [activeMode] engine runs background loops and ingests game telemetry.
 */
class ResearchViewModel(application: Application) : AndroidViewModel(application), NetworkEventListener {

    private val db = (application as AviatorLabApplication).database
    private val modePrefs by lazy {
        application.getSharedPreferences("engine_mode_prefs", Context.MODE_PRIVATE)
    }

    private val _activeMode = MutableLiveData(
        EngineMode.fromCode(modePrefs.getString("active_engine_mode", EngineMode.COLOUR.code))
    )
    val activeMode: LiveData<EngineMode> = _activeMode

    private val _diagnosticsLog = MutableLiveData<List<String>>(emptyList())
    val diagnosticsLog: LiveData<List<String>> = _diagnosticsLog
    private val logs = mutableListOf<String>()

    private val _trafficItems = MutableLiveData<List<TrafficItem>>(emptyList())
    val trafficItems: LiveData<List<TrafficItem>> = _trafficItems
    private val trafficBuffer = mutableListOf<TrafficItem>()
    private var lastTrafficPostTime = 0L

    private val _webConnectionStatus = MutableLiveData("CONNECTING")
    val webConnectionStatus: LiveData<String> = _webConnectionStatus

    @Volatile
    var isPaused: Boolean = false
        private set

    val aviatorEngine: AviatorEngine = AviatorEngine(application, db, viewModelScope, ::onDiagnosticsReceived)
    val colourEngine: ColourPredictionEngine = ColourPredictionEngine(application, viewModelScope, ::onDiagnosticsReceived)

    init {
        val initialMode = _activeMode.value ?: EngineMode.COLOUR
        applyEngineActivation(initialMode)
    }

    fun switchEngineMode(mode: EngineMode) {
        if (_activeMode.value == mode) return
        modePrefs.edit().putString("active_engine_mode", mode.code).apply()
        _activeMode.postValue(mode)
        applyEngineActivation(mode)
    }

    private fun applyEngineActivation(mode: EngineMode) {
        when (mode) {
            EngineMode.AVIATOR -> {
                colourEngine.stop()
                aviatorEngine.start()
            }
            EngineMode.COLOUR -> {
                aviatorEngine.stop()
                colourEngine.start()
            }
        }
    }

    fun setWebConnectionStatus(status: String) {
        _webConnectionStatus.postValue(status)
        if (_activeMode.value == EngineMode.AVIATOR) {
            aviatorEngine.setConnectionStatus(status)
        }
    }

    fun togglePause(): Boolean {
        isPaused = !isPaused
        val label = if (isPaused) "PAUSED" else "CONNECTED"
        _webConnectionStatus.postValue(label)
        if (_activeMode.value == EngineMode.AVIATOR) {
            aviatorEngine.setConnectionStatus(label)
        }
        return isPaused
    }

    override fun onRawEventReceived(transport: String, direction: String, payload: String?, size: Int) {
        if (isPaused) return

        val safePayload = payload ?: ""
        val item = TrafficItem(
            transport = transport,
            direction = direction,
            payload = safePayload,
            size = size.coerceAtLeast(safePayload.length)
        )
        val now = System.currentTimeMillis()
        synchronized(trafficBuffer) {
            if (trafficBuffer.size >= 300) trafficBuffer.removeAt(0)
            trafficBuffer.add(item)
            if (now - lastTrafficPostTime >= 250) {
                lastTrafficPostTime = now
                _trafficItems.postValue(trafficBuffer.toList())
            }
        }

        val requestUrl = extractUrlFromPayload(transport, safePayload)
        val isColour = transport == "WINGO_DOM" || colourEngine.isColourTraffic(requestUrl, safePayload)

        when (_activeMode.value) {
            EngineMode.COLOUR -> {
                if (isColour) {
                    colourEngine.processNetworkPayload(transport, requestUrl, safePayload)
                }
            }
            EngineMode.AVIATOR -> {
                if (!isColour) {
                    aviatorEngine.processRawEvent(transport, direction, payload)
                }
            }
            null -> Unit
        }
    }

    override fun onAnimationStutter(deltaMs: Double, multiplierStr: String) {
        if (isPaused || _activeMode.value != EngineMode.AVIATOR) return
        aviatorEngine.onAnimationStutter(deltaMs, multiplierStr)
    }

    override fun onDiagnosticsReceived(message: String) {
        synchronized(logs) {
            if (logs.size > 200) logs.removeAt(0)
            logs.add("[${System.currentTimeMillis()}] $message")
            _diagnosticsLog.postValue(logs.toList())
        }

        val transport = when {
            message.startsWith("[CONSOLE_LOG]") -> "CONSOLE"
            message.startsWith("[CONSOLE_WARN]") -> "CONSOLE"
            message.startsWith("[CONSOLE_ERROR]") -> "CONSOLE"
            message.startsWith("[CONSOLE_INFO]") -> "CONSOLE"
            message.startsWith("[IFRAME]") -> "IFRAME"
            else -> "INTERNAL"
        }
        val direction = when {
            message.startsWith("[CONSOLE_WARN]") -> "WARN"
            message.startsWith("[CONSOLE_ERROR]") -> "ERROR"
            message.startsWith("[CONSOLE_INFO]") -> "INFO"
            else -> "LOG"
        }
        val cleanMsg = message.substringAfter("] ").trim()
        val item = TrafficItem(
            transport = transport,
            direction = direction,
            payload = cleanMsg,
            size = cleanMsg.length
        )
        synchronized(trafficBuffer) {
            if (trafficBuffer.size >= 300) trafficBuffer.removeAt(0)
            trafficBuffer.add(item)
            _trafficItems.postValue(trafficBuffer.toList())
        }
    }

    fun clearTraffic() {
        synchronized(trafficBuffer) {
            trafficBuffer.clear()
            _trafficItems.postValue(emptyList())
        }
    }

    fun getTrafficExportText(filter: String = "", category: String = "ALL"): String {
        val list = synchronized(trafficBuffer) { trafficBuffer.toList() }
        val filtered = list.filter { item ->
            val matchCategory = when (category) {
                "ALL" -> true
                "WEBSOCKET" -> item.transport.equals("WEBSOCKET", ignoreCase = true)
                "CONSOLE" -> item.transport.equals("CONSOLE", ignoreCase = true)
                "NETWORK" -> item.transport.equals("FETCH", ignoreCase = true) || item.transport.equals("XHR", ignoreCase = true)
                "DOM" -> item.transport.equals("DOM", ignoreCase = true) ||
                    item.transport.equals("CANVAS", ignoreCase = true) ||
                    item.transport.equals("WINGO_DOM", ignoreCase = true)
                else -> true
            }
            val matchQuery = if (filter.isEmpty()) true else {
                item.payload.contains(filter, ignoreCase = true) ||
                    item.transport.contains(filter, ignoreCase = true) ||
                    item.direction.contains(filter, ignoreCase = true)
            }
            matchCategory && matchQuery
        }

        val sb = StringBuilder()
        sb.append("=== SIGNAL LAB TRAFFIC DUMP ===\n")
        sb.append("Active Engine: ${_activeMode.value?.displayName}\n")
        sb.append("Packets: ${filtered.size}\n\n")
        for (item in filtered) {
            sb.append("[${item.getFormattedTime()}] [${item.transport}] [${item.direction}] (${item.size} B)\n")
            sb.append(item.payload).append("\n\n")
        }
        return sb.toString()
    }

    suspend fun exportCsvForType(type: String): File {
        return if (type.equals("COLOUR_AUDIT", ignoreCase = true)) {
            colourEngine.exportCsvFile()
        } else {
            aviatorEngine.exportCsv(type)
        }
    }

    private fun extractUrlFromPayload(defaultTransport: String, safePayload: String): String {
        if (!safePayload.contains("\"__url\"")) return defaultTransport
        return try {
            val match = Regex("\"__url\"\\s*:\\s*\"([^\"]+)\"").find(safePayload)
            match?.groupValues?.getOrNull(1) ?: defaultTransport
        } catch (_: Exception) {
            defaultTransport
        }
    }

    override fun onCleared() {
        super.onCleared()
        aviatorEngine.stop()
        colourEngine.stop()
    }
}
