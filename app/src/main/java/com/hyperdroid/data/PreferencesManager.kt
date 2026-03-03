package com.hyperdroid.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "hyperdroid_prefs")

@Singleton
class PreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    data class HostLlmBridgeConfig(
        val enabled: Boolean = false,
        val upstreamUrl: String = "http://127.0.0.1:8080",
        val port: Int = 11434,
        val token: String = "",
        val upstreamBearerToken: String = ""
    )

    data class VmLlmState(
        val modelPath: String = "/root/models/model.gguf",
        val lastProvisionedAt: Long? = null,
        val lastProvisionError: String? = null,
        val lastBenchTokensPerSec: Double? = null,
        val lastBenchAt: Long? = null
    )

    private object Keys {
        val SETUP_COMPLETED = booleanPreferencesKey("setup_completed")
        val SETUP_STEP = intPreferencesKey("setup_current_step")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val HOST_LLM_BRIDGE_ENABLED = booleanPreferencesKey("host_llm_bridge_enabled")
        val HOST_LLM_BRIDGE_UPSTREAM_URL = stringPreferencesKey("host_llm_bridge_upstream_url")
        val HOST_LLM_BRIDGE_PORT = intPreferencesKey("host_llm_bridge_port")
        val HOST_LLM_BRIDGE_TOKEN = stringPreferencesKey("host_llm_bridge_token")
        val HOST_LLM_BRIDGE_UPSTREAM_BEARER =
            stringPreferencesKey("host_llm_bridge_upstream_bearer")
    }

    private fun vmModelPathKey(vmId: String) =
        stringPreferencesKey("vm_llm_${vmId}_model_path")
    private fun vmLastProvisionAtKey(vmId: String) =
        stringPreferencesKey("vm_llm_${vmId}_last_provision_at")
    private fun vmLastProvisionErrorKey(vmId: String) =
        stringPreferencesKey("vm_llm_${vmId}_last_provision_error")
    private fun vmLastBenchTpsKey(vmId: String) =
        stringPreferencesKey("vm_llm_${vmId}_last_bench_tps")
    private fun vmLastBenchAtKey(vmId: String) =
        stringPreferencesKey("vm_llm_${vmId}_last_bench_at")

    val isSetupCompleted: Flow<Boolean> = context.dataStore.data
        .map { prefs -> prefs[Keys.SETUP_COMPLETED] ?: false }

    val currentSetupStep: Flow<Int> = context.dataStore.data
        .map { prefs -> prefs[Keys.SETUP_STEP] ?: 0 }

    val themeMode: Flow<String> = context.dataStore.data
        .map { prefs -> prefs[Keys.THEME_MODE] ?: "system" }

    val hostLlmBridgeConfig: Flow<HostLlmBridgeConfig> = context.dataStore.data
        .map { prefs ->
            HostLlmBridgeConfig(
                enabled = prefs[Keys.HOST_LLM_BRIDGE_ENABLED] ?: false,
                upstreamUrl = prefs[Keys.HOST_LLM_BRIDGE_UPSTREAM_URL] ?: "http://127.0.0.1:8080",
                port = prefs[Keys.HOST_LLM_BRIDGE_PORT] ?: 11434,
                token = prefs[Keys.HOST_LLM_BRIDGE_TOKEN] ?: "",
                upstreamBearerToken = prefs[Keys.HOST_LLM_BRIDGE_UPSTREAM_BEARER] ?: ""
            )
        }

    suspend fun setSetupCompleted(completed: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SETUP_COMPLETED] = completed
        }
    }

    suspend fun setSetupStep(step: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SETUP_STEP] = step
        }
    }

    suspend fun setThemeMode(mode: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode
        }
    }

    suspend fun setHostLlmBridgeEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_LLM_BRIDGE_ENABLED] = enabled
        }
    }

    suspend fun setHostLlmBridgeUpstreamUrl(url: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_LLM_BRIDGE_UPSTREAM_URL] = url
        }
    }

    suspend fun setHostLlmBridgePort(port: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_LLM_BRIDGE_PORT] = port
        }
    }

    suspend fun setHostLlmBridgeToken(token: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_LLM_BRIDGE_TOKEN] = token
        }
    }

    suspend fun setHostLlmBridgeUpstreamBearerToken(token: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_LLM_BRIDGE_UPSTREAM_BEARER] = token
        }
    }

    suspend fun getHostLlmBridgeConfig(): HostLlmBridgeConfig {
        return hostLlmBridgeConfig.first()
    }

    suspend fun getVmLlmState(vmId: String): VmLlmState {
        val prefs = context.dataStore.data.first()
        val modelPath = prefs[vmModelPathKey(vmId)] ?: "/root/models/model.gguf"
        val lastProvisionedAt = prefs[vmLastProvisionAtKey(vmId)]?.toLongOrNull()
        val lastProvisionError = prefs[vmLastProvisionErrorKey(vmId)]
        val lastBenchTokens = prefs[vmLastBenchTpsKey(vmId)]?.toDoubleOrNull()
        val lastBenchAt = prefs[vmLastBenchAtKey(vmId)]?.toLongOrNull()
        return VmLlmState(
            modelPath = modelPath,
            lastProvisionedAt = lastProvisionedAt,
            lastProvisionError = lastProvisionError,
            lastBenchTokensPerSec = lastBenchTokens,
            lastBenchAt = lastBenchAt
        )
    }

    suspend fun setVmLlmModelPath(vmId: String, modelPath: String) {
        context.dataStore.edit { prefs ->
            prefs[vmModelPathKey(vmId)] = modelPath
        }
    }

    suspend fun setVmLlmProvisionResult(vmId: String, succeeded: Boolean, error: String?) {
        context.dataStore.edit { prefs ->
            if (succeeded) {
                prefs[vmLastProvisionAtKey(vmId)] = System.currentTimeMillis().toString()
                prefs.remove(vmLastProvisionErrorKey(vmId))
            } else {
                prefs[vmLastProvisionErrorKey(vmId)] = error ?: "unknown error"
            }
        }
    }

    suspend fun setVmLlmBenchmark(vmId: String, tokensPerSec: Double?) {
        context.dataStore.edit { prefs ->
            if (tokensPerSec != null) {
                prefs[vmLastBenchTpsKey(vmId)] = tokensPerSec.toString()
                prefs[vmLastBenchAtKey(vmId)] = System.currentTimeMillis().toString()
            } else {
                prefs.remove(vmLastBenchTpsKey(vmId))
                prefs.remove(vmLastBenchAtKey(vmId))
            }
        }
    }
}
