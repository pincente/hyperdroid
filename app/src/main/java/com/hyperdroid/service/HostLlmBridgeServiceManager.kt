package com.hyperdroid.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HostLlmBridgeServiceManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val _runningState = MutableStateFlow(false)
    val runningState: StateFlow<Boolean> = _runningState.asStateFlow()

    fun startBridge() {
        val intent = Intent(context, HostLlmBridgeService::class.java).apply {
            action = HostLlmBridgeService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stopBridge() {
        _runningState.value = false
        val intent = Intent(context, HostLlmBridgeService::class.java).apply {
            action = HostLlmBridgeService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun setRunning(isRunning: Boolean) {
        _runningState.value = isRunning
    }
}
