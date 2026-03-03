package com.hyperdroid.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hyperdroid.data.PreferencesManager
import com.hyperdroid.service.HostLlmBridgeServiceManager
import com.hyperdroid.vm.VMEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesManager: PreferencesManager,
    private val hostLlmBridgeServiceManager: HostLlmBridgeServiceManager,
    private val vmEngine: VMEngine
) : ViewModel() {

    data class HostLlmBridgeUiState(
        val enabled: Boolean = false,
        val upstreamUrl: String = "http://127.0.0.1:8080",
        val port: Int = 11434,
        val token: String = "",
        val upstreamBearerToken: String = "",
        val hostIp: String? = null,
        val isRunning: Boolean = false
    ) {
        val vmCurlExample: String
            get() {
                val ip = hostIp ?: "<host-ip>"
                return "curl -s http://$ip:$port/health"
            }
    }

    val themeMode: StateFlow<String> = preferencesManager.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "system")

    val hostLlmBridgeUiState: StateFlow<HostLlmBridgeUiState> = combine(
        preferencesManager.hostLlmBridgeConfig,
        hostLlmBridgeServiceManager.runningState
    ) { config, isRunning ->
        HostLlmBridgeUiState(
            enabled = config.enabled,
            upstreamUrl = config.upstreamUrl,
            port = config.port,
            token = config.token,
            upstreamBearerToken = config.upstreamBearerToken,
            hostIp = vmEngine.getHostAvfIp(),
            isRunning = isRunning
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HostLlmBridgeUiState())

    init {
        viewModelScope.launch {
            ensureBridgeToken()
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            preferencesManager.setThemeMode(mode)
        }
    }

    fun setHostLlmBridgeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                ensureBridgeToken()
            }
            preferencesManager.setHostLlmBridgeEnabled(enabled)
            if (enabled) {
                hostLlmBridgeServiceManager.startBridge()
            } else {
                hostLlmBridgeServiceManager.stopBridge()
            }
        }
    }

    fun setHostLlmBridgeUpstreamUrl(url: String) {
        viewModelScope.launch {
            preferencesManager.setHostLlmBridgeUpstreamUrl(url.trim())
        }
    }

    fun setHostLlmBridgePort(portText: String) {
        val parsed = portText.toIntOrNull() ?: return
        val clamped = parsed.coerceIn(1024, 65535)
        viewModelScope.launch {
            preferencesManager.setHostLlmBridgePort(clamped)
        }
    }

    fun setHostLlmBridgeToken(token: String) {
        viewModelScope.launch {
            preferencesManager.setHostLlmBridgeToken(token.trim())
        }
    }

    fun regenerateHostLlmBridgeToken() {
        viewModelScope.launch {
            preferencesManager.setHostLlmBridgeToken(generateToken())
        }
    }

    fun setHostLlmBridgeUpstreamBearerToken(token: String) {
        viewModelScope.launch {
            preferencesManager.setHostLlmBridgeUpstreamBearerToken(token.trim())
        }
    }

    fun restartHostLlmBridge() {
        viewModelScope.launch {
            val config = preferencesManager.hostLlmBridgeConfig.first()
            if (!config.enabled) return@launch
            ensureBridgeToken()
            hostLlmBridgeServiceManager.stopBridge()
            hostLlmBridgeServiceManager.startBridge()
        }
    }

    fun resetSetup() {
        viewModelScope.launch {
            preferencesManager.setSetupCompleted(false)
            preferencesManager.setSetupStep(0)
        }
    }

    private suspend fun ensureBridgeToken() {
        val config = preferencesManager.hostLlmBridgeConfig.first()
        if (config.token.isBlank()) {
            preferencesManager.setHostLlmBridgeToken(generateToken())
        }
    }

    private fun generateToken(): String {
        return UUID.randomUUID().toString().replace("-", "")
    }
}
