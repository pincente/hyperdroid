package com.hyperdroid.ui.terminal

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hyperdroid.data.PreferencesManager
import com.hyperdroid.data.VMRepository
import com.hyperdroid.model.VMStatus
import com.hyperdroid.vm.VMEngine
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import javax.inject.Inject

@HiltViewModel
class TerminalViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val vmEngine: VMEngine,
    private val vmRepository: VMRepository,
    private val preferencesManager: PreferencesManager,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    companion object {
        private const val TAG = "TerminalVM"
        private const val SSH_PORT = 22
        private const val SSH_USER = "root"
        private const val SSH_PASSWORD = "hyperdroid"
        private const val SSH_CONNECT_TIMEOUT = 10_000
        private const val SSH_RETRY_DELAY = 3_000L
        private const val SSH_MAX_RETRIES = 60 // ~3 minutes total
        private const val REMOTE_EXEC_TIMEOUT_MS = 60 * 60 * 1000L
        private const val REMOTE_SHORT_TIMEOUT_MS = 60_000L
        private const val DEFAULT_MODEL_PATH = "/root/models/model.gguf"
        private const val LLAMA_SERVER_PORT = 8080
        private const val LLAMA_SERVER_HOST = "0.0.0.0"
        private const val LLAMA_INSTALL_LOG = "/var/log/hyperdroid-llama-install.log"
        private const val LLAMA_SERVER_LOG = "/var/log/llama-server.log"
    }

    private val vmId: String = checkNotNull(savedStateHandle["vmId"])

    data class TerminalUiState(
        val vmName: String = "",
        val vmStatus: VMStatus = VMStatus.STOPPED,
        val vmIp: String? = null,
        val outputLines: List<String> = emptyList(),
        val isConnected: Boolean = false,
        val connectionMode: ConnectionMode = ConnectionMode.NONE,
        val startupDiagnostics: StartupDiagnostics = StartupDiagnostics(),
        val nativeLlm: NativeLlmState = NativeLlmState()
    )

    enum class ConnectionMode { NONE, CONSOLE, SSH }
    enum class DiagnosticStep { PENDING, OK, FAILED }
    enum class NativeLlmReadiness { UNKNOWN, READY, NOT_READY, CHECKING }

    data class StartupDiagnostics(
        val vmRuntimeStatus: VMStatus = VMStatus.STOPPED,
        val hostTapIp: String? = null,
        val ipDiscovery: DiagnosticStep = DiagnosticStep.PENDING,
        val ssh: DiagnosticStep = DiagnosticStep.PENDING,
        val attempt: Int = 0,
        val detail: String? = null
    )

    data class NativeLlmState(
        val modelPath: String = DEFAULT_MODEL_PATH,
        val readiness: NativeLlmReadiness = NativeLlmReadiness.UNKNOWN,
        val serverRunning: Boolean = false,
        val isBusy: Boolean = false,
        val uploadProgressPercent: Int? = null,
        val statusMessage: String? = null,
        val lastErrorCode: String? = null,
        val lastBenchTokensPerSec: Double? = null,
        val lastBenchAt: Long? = null
    )

    private val _uiState = MutableStateFlow(TerminalUiState())
    val uiState: StateFlow<TerminalUiState> = _uiState.asStateFlow()

    private var readerJob: Job? = null
    private var consoleOutputPfd: ParcelFileDescriptor? = null
    private var consoleInputPfd: ParcelFileDescriptor? = null
    private var consoleWriter: OutputStreamWriter? = null

    // SSH state
    private var sshSession: Session? = null
    private var sshChannel: ChannelShell? = null
    private var sshOutputStream: OutputStream? = null

    private val maxLines = 1000

    init {
        loadVMInfo()
        loadNativeLlmState()
        connect()
    }

    private fun loadVMInfo() {
        viewModelScope.launch {
            vmRepository.getVMById(vmId)?.let { vm ->
                val runtimeStatus = vmEngine.getVMStatus(vmId)
                val effectiveStatus = if (runtimeStatus != VMStatus.STOPPED) runtimeStatus else vm.status
                _uiState.update {
                    it.copy(
                        vmName = vm.name,
                        vmStatus = effectiveStatus,
                        startupDiagnostics = it.startupDiagnostics.copy(
                            vmRuntimeStatus = effectiveStatus,
                            hostTapIp = vmEngine.getHostAvfIp()
                        )
                    )
                }
            }
        }
    }

    private fun loadNativeLlmState() {
        viewModelScope.launch {
            val persisted = preferencesManager.getVmLlmState(vmId)
            _uiState.update {
                it.copy(
                    nativeLlm = it.nativeLlm.copy(
                        modelPath = persisted.modelPath,
                        statusMessage = persisted.lastProvisionError,
                        lastBenchTokensPerSec = persisted.lastBenchTokensPerSec,
                        lastBenchAt = persisted.lastBenchAt
                    )
                )
            }
        }
    }

    private fun connect() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshRuntimeDiagnostics(
                attempt = 0,
                ipDiscovery = DiagnosticStep.PENDING,
                ssh = DiagnosticStep.PENDING,
                detail = "Trying console connection"
            )

            // Try console first (works on debuggable builds)
            if (tryConsoleConnect()) {
                _uiState.update {
                    it.copy(
                        startupDiagnostics = it.startupDiagnostics.copy(
                            detail = "Connected through VM console"
                        )
                    )
                }
                return@launch
            }

            // Fall back to SSH
            appendLine("[Console not available on this device, connecting via SSH...]")
            connectSSH()
        }
    }

    private fun tryConsoleConnect(): Boolean {
        try {
            consoleOutputPfd = vmEngine.getConsoleOutput(vmId)
            if (consoleOutputPfd == null) {
                Log.d(TAG, "Console output unavailable for VM $vmId")
                return false
            }

            try {
                consoleInputPfd = vmEngine.getConsoleInput(vmId)
            } catch (e: Exception) {
                Log.d(TAG, "Console input lookup failed for VM $vmId: ${e.message}")
            }

            _uiState.update { it.copy(isConnected = true, connectionMode = ConnectionMode.CONSOLE) }
            consoleInputPfd?.let {
                consoleWriter = OutputStreamWriter(
                    ParcelFileDescriptor.AutoCloseOutputStream(it)
                )
            }
            if (consoleWriter == null) {
                Log.d(TAG, "Console input unavailable for VM $vmId, falling back to SSH")
                // Have output but no input — not fully usable, try SSH instead
                try { consoleOutputPfd?.close() } catch (_: Exception) {}
                consoleOutputPfd = null
                return false
            }
            startConsoleReading()
            Log.i(TAG, "Connected to VM console for $vmId")
            return true
        } catch (e: Exception) {
            Log.d(TAG, "Console connection failed for VM $vmId: ${e.message}")
            return false
        }
    }

    private fun startConsoleReading() {
        readerJob = viewModelScope.launch(Dispatchers.IO) {
            val pfd = consoleOutputPfd ?: return@launch
            try {
                val reader = BufferedReader(
                    InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd))
                )
                while (isActive) {
                    val line = reader.readLine() ?: break
                    appendLine(line)
                }
            } catch (e: Exception) {
                if (isActive) appendLine("[Connection lost: ${e.message}]")
            } finally {
                _uiState.update { it.copy(isConnected = false, connectionMode = ConnectionMode.NONE) }
            }
        }
    }

    private suspend fun connectSSH() {
        // Wait for VM to get an IP and SSH to be ready
        var vmIp: String? = null

        refreshRuntimeDiagnostics(
            attempt = 0,
            ipDiscovery = DiagnosticStep.PENDING,
            ssh = DiagnosticStep.PENDING,
            detail = "Waiting for VM network on avf_tap_fixed"
        )

        for (attempt in 1..SSH_MAX_RETRIES) {
            val vmStatus = refreshRuntimeDiagnostics(attempt = attempt)
            if (vmStatus == VMStatus.STOPPED || vmStatus == VMStatus.ERROR) {
                appendLine("[VM is $vmStatus - cannot continue SSH connection]")
                _uiState.update {
                    it.copy(
                        startupDiagnostics = it.startupDiagnostics.copy(
                            ipDiscovery = DiagnosticStep.FAILED,
                            ssh = DiagnosticStep.FAILED,
                            detail = "VM status is $vmStatus"
                        )
                    )
                }
                return
            }

            vmIp = vmEngine.discoverVMIp()
            if (vmIp != null) {
                _uiState.update {
                    it.copy(
                        vmIp = vmIp,
                        startupDiagnostics = it.startupDiagnostics.copy(
                            ipDiscovery = DiagnosticStep.OK,
                            detail = "Discovered VM IP: $vmIp"
                        )
                    )
                }
                appendLine("[VM IP: $vmIp]")

                // Try SSH connection
                try {
                    val jsch = JSch()
                    val session = jsch.getSession(SSH_USER, vmIp, SSH_PORT)
                    session.setPassword(SSH_PASSWORD)
                    session.setConfig("StrictHostKeyChecking", "no")
                    session.setConfig("PreferredAuthentications", "password")
                    session.connect(SSH_CONNECT_TIMEOUT)

                    val channel = session.openChannel("shell") as ChannelShell
                    channel.setPtyType("xterm", 120, 40, 0, 0)

                    sshSession = session
                    sshChannel = channel
                    sshOutputStream = channel.outputStream

                    channel.connect(SSH_CONNECT_TIMEOUT)

                    _uiState.update {
                        it.copy(
                            isConnected = true,
                            connectionMode = ConnectionMode.SSH,
                            startupDiagnostics = it.startupDiagnostics.copy(
                                ssh = DiagnosticStep.OK,
                                detail = "SSH connected to $vmIp"
                            )
                        )
                    }
                    appendLine("[Connected via SSH to $vmIp]")
                    Log.i(TAG, "SSH connected to $vmIp")

                    startSSHReading()
                    refreshNativeLlmStatus()
                    return
                } catch (e: Exception) {
                    Log.d(TAG, "SSH attempt $attempt failed: ${e.message}")
                    _uiState.update {
                        it.copy(
                            startupDiagnostics = it.startupDiagnostics.copy(
                                ssh = DiagnosticStep.PENDING,
                                detail = "SSH attempt $attempt failed: ${shortMessage(e.message)}"
                            )
                        )
                    }
                    if (attempt < SSH_MAX_RETRIES) {
                        appendLine("[SSH connecting... (attempt $attempt)]")
                    }
                }
            } else {
                _uiState.update {
                    it.copy(
                        startupDiagnostics = it.startupDiagnostics.copy(
                            ipDiscovery = DiagnosticStep.PENDING,
                            detail = "No VM IP yet (attempt $attempt)"
                        )
                    )
                }
                if (attempt == 1) {
                    appendLine("[Waiting for VM network...]")
                } else if (attempt % 10 == 0) {
                    appendLine("[Still waiting for VM network... (attempt $attempt)]")
                }
            }
            delay(SSH_RETRY_DELAY)
        }

        appendLine("[Failed to connect via SSH after ${SSH_MAX_RETRIES} attempts]")
        if (vmIp != null) {
            appendLine("[VM IP: $vmIp — SSH may not be available yet]")
            _uiState.update {
                it.copy(
                    startupDiagnostics = it.startupDiagnostics.copy(
                        ipDiscovery = DiagnosticStep.OK,
                        ssh = DiagnosticStep.FAILED,
                        detail = "VM reachable at $vmIp but SSH did not come up"
                    )
                )
            }
        } else {
            appendLine("[Could not discover VM IP address]")
            _uiState.update {
                it.copy(
                    startupDiagnostics = it.startupDiagnostics.copy(
                        ipDiscovery = DiagnosticStep.FAILED,
                        ssh = DiagnosticStep.FAILED,
                        detail = "Could not discover VM IP address"
                    )
                )
            }
        }
    }

    private fun startSSHReading() {
        readerJob = viewModelScope.launch(Dispatchers.IO) {
            val channel = sshChannel ?: return@launch
            try {
                val inputStream = channel.inputStream
                val buffer = ByteArray(4096)
                val lineBuilder = StringBuilder()

                while (isActive && channel.isConnected) {
                    val available = inputStream.available()
                    if (available > 0) {
                        val n = inputStream.read(buffer, 0, minOf(available, buffer.size))
                        if (n <= 0) break
                        val text = String(buffer, 0, n)
                        // Process character by character for line handling
                        for (ch in text) {
                            when (ch) {
                                '\n' -> {
                                    appendLine(lineBuilder.toString())
                                    lineBuilder.clear()
                                }
                                '\r' -> { } // ignore CR
                                else -> lineBuilder.append(ch)
                            }
                        }
                    } else {
                        // Flush partial line if no more data coming
                        if (lineBuilder.isNotEmpty()) {
                            appendLine(lineBuilder.toString())
                            lineBuilder.clear()
                        }
                        delay(50)
                    }
                }
            } catch (e: Exception) {
                if (isActive) appendLine("[SSH connection lost: ${e.message}]")
            } finally {
                _uiState.update { it.copy(isConnected = false, connectionMode = ConnectionMode.NONE) }
            }
        }
    }

    fun sendCommand(command: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (_uiState.value.connectionMode) {
                    ConnectionMode.CONSOLE -> {
                        consoleWriter?.let { writer ->
                            writer.write(command + "\n")
                            writer.flush()
                        }
                    }
                    ConnectionMode.SSH -> {
                        sshOutputStream?.let { out ->
                            out.write((command + "\n").toByteArray())
                            out.flush()
                        }
                    }
                    ConnectionMode.NONE -> {
                        appendLine("[Not connected]")
                    }
                }
            } catch (e: Exception) {
                appendLine("[Send failed: ${e.message}]")
            }
        }
    }

    fun sendRawBytes(bytes: ByteArray) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (_uiState.value.connectionMode) {
                    ConnectionMode.CONSOLE -> {
                        consoleWriter?.let { writer ->
                            writer.write(String(bytes))
                            writer.flush()
                        }
                    }
                    ConnectionMode.SSH -> {
                        sshOutputStream?.let { out ->
                            out.write(bytes)
                            out.flush()
                        }
                    }
                    ConnectionMode.NONE -> { }
                }
            } catch (_: Exception) { }
        }
    }

    fun updateModelPath(modelPath: String) {
        val trimmed = modelPath.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            preferencesManager.setVmLlmModelPath(vmId, trimmed)
            _uiState.update {
                it.copy(nativeLlm = it.nativeLlm.copy(modelPath = trimmed))
            }
            if (_uiState.value.connectionMode == ConnectionMode.SSH) {
                refreshNativeLlmStatus()
            }
        }
    }

    fun installLlamaCpp() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "install llama.cpp")) return@launch

            setNativeBusy(
                true,
                statusMessage = "Installing llama.cpp in VM...",
                readiness = NativeLlmReadiness.CHECKING,
                errorCode = null
            )
            appendLine("[Native LLM] Installing llama.cpp and dependencies...")

            val installScript = """
                set -euo pipefail
                LOG=${shQuote(LLAMA_INSTALL_LOG)}
                mkdir -p /var/log
                {
                  export DEBIAN_FRONTEND=noninteractive
                  apt-get update
                  apt-get install -y build-essential cmake git curl ca-certificates pkg-config
                  if [ ! -d /opt/llama.cpp/.git ]; then
                    rm -rf /opt/llama.cpp
                    git clone --depth=1 https://github.com/ggml-org/llama.cpp /opt/llama.cpp
                  fi
                  cd /opt/llama.cpp
                  cmake -B build -DGGML_NATIVE=ON -DCMAKE_BUILD_TYPE=Release
                  cmake --build build -j"$(nproc)"
                  install -m755 build/bin/llama-cli /usr/local/bin/llama-cli || true
                  install -m755 build/bin/llama-server /usr/local/bin/llama-server || true
                  install -m755 build/bin/llama-bench /usr/local/bin/llama-bench || true
                  mkdir -p /root/models /etc/hyperdroid
                } >"${'$'}LOG" 2>&1
                echo "INSTALL_OK"
            """.trimIndent()

            val result = runRemoteCommand(bashCommand(installScript), REMOTE_EXEC_TIMEOUT_MS)
            if (result.exitCode == 0) {
                appendLine("[Native LLM] install complete")
                preferencesManager.setVmLlmProvisionResult(vmId, succeeded = true, error = null)
                setNativeBusy(
                    false,
                    statusMessage = "llama.cpp installed",
                    readiness = NativeLlmReadiness.READY,
                    errorCode = null
                )
            } else {
                val tail = runRemoteCommand(
                    bashCommand("tail -n 60 ${shQuote(LLAMA_INSTALL_LOG)} || true"),
                    REMOTE_SHORT_TIMEOUT_MS
                )
                appendLine("[Native LLM] install failed (exit ${result.exitCode})")
                if (tail.stdout.isNotBlank()) {
                    appendLine("[Native LLM] install log tail:")
                    tail.stdout.lines().forEach { appendLine(it) }
                } else if (result.stderr.isNotBlank()) {
                    appendLine(result.stderr.take(1200))
                }
                val msg = "install failed (exit ${result.exitCode})"
                preferencesManager.setVmLlmProvisionResult(vmId, succeeded = false, error = msg)
                setNativeBusy(
                    false,
                    statusMessage = msg,
                    readiness = NativeLlmReadiness.NOT_READY,
                    errorCode = "LLAMA_INSTALL_FAILED"
                )
            }
            refreshNativeLlmStatus()
        }
    }

    fun uploadModel(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "upload model")) return@launch
            val session = sshSession ?: run {
                setNativeBusy(
                    false,
                    statusMessage = "SSH session unavailable",
                    errorCode = "SSH_UNREACHABLE",
                    uploadProgress = null
                )
                return@launch
            }

            val fileName = resolveDisplayName(uri)
                ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                ?.ifBlank { null }
                ?: "model.gguf"
            val remotePath = "/root/models/$fileName"
            val fileSize = resolveContentSize(uri)

            setNativeBusy(
                true,
                statusMessage = "Uploading $fileName",
                errorCode = null,
                uploadProgress = 0
            )
            appendLine("[Native LLM] Uploading model to $remotePath")
            runRemoteCommand(
                bashCommand("mkdir -p /root/models"),
                REMOTE_SHORT_TIMEOUT_MS
            )

            var sftp: ChannelSftp? = null
            try {
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    sftp = (session.openChannel("sftp") as ChannelSftp).also { it.connect(SSH_CONNECT_TIMEOUT) }
                    val monitor = object : com.jcraft.jsch.SftpProgressMonitor {
                        private var transferred: Long = 0L
                        private var total: Long = fileSize ?: -1L
                        private var lastPercent = -1

                        override fun init(op: Int, src: String?, dest: String?, max: Long) {
                            if (max > 0) total = max
                        }

                        override fun count(count: Long): Boolean {
                            transferred += count
                            if (total > 0) {
                                val percent = ((transferred * 100.0) / total).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    _uiState.update {
                                        it.copy(
                                            nativeLlm = it.nativeLlm.copy(uploadProgressPercent = percent)
                                        )
                                    }
                                }
                            }
                            return true
                        }

                        override fun end() {
                            _uiState.update {
                                it.copy(nativeLlm = it.nativeLlm.copy(uploadProgressPercent = 100))
                            }
                        }
                    }
                    sftp?.put(input, remotePath, monitor, ChannelSftp.OVERWRITE)
                } ?: run {
                    appendLine("[Native LLM] Could not open selected file")
                    setNativeBusy(
                        false,
                        statusMessage = "Model upload failed",
                        errorCode = "MODEL_UPLOAD_OPEN_FAILED",
                        uploadProgress = null
                    )
                    return@launch
                }

                preferencesManager.setVmLlmModelPath(vmId, remotePath)
                _uiState.update {
                    it.copy(
                        nativeLlm = it.nativeLlm.copy(
                            modelPath = remotePath,
                            statusMessage = "Uploaded $fileName",
                            uploadProgressPercent = null
                        )
                    )
                }
                appendLine("[Native LLM] Upload complete: $remotePath")
                setNativeBusy(false, statusMessage = "Model uploaded", uploadProgress = null)
            } catch (e: Exception) {
                appendLine("[Native LLM] Upload failed: ${e.message}")
                setNativeBusy(
                    false,
                    statusMessage = "Model upload failed",
                    errorCode = "MODEL_UPLOAD_FAILED",
                    uploadProgress = null
                )
            } finally {
                try { sftp?.disconnect() } catch (_: Exception) {}
            }
            refreshNativeLlmStatus()
        }
    }

    fun startLlamaServer() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "start llama-server")) return@launch
            val modelPath = _uiState.value.nativeLlm.modelPath
            val escapedModel = shQuote(modelPath)
            setNativeBusy(true, statusMessage = "Starting llama-server...", errorCode = null)
            val startScript = """
                set -euo pipefail
                mkdir -p /root/models
                LLAMA_SERVER="$(command -v llama-server || true)"
                if [ -z "${'$'}LLAMA_SERVER" ] && [ -x /opt/llama.cpp/build/bin/llama-server ]; then
                  LLAMA_SERVER=/opt/llama.cpp/build/bin/llama-server
                fi
                if [ -z "${'$'}LLAMA_SERVER" ]; then
                  echo "SERVER_BINARY_MISSING"
                  exit 43
                fi
                if [ ! -f $escapedModel ]; then
                  echo "MODEL_MISSING"
                  exit 42
                fi
                pkill -x llama-server || true
                nohup "${'$'}LLAMA_SERVER" -m $escapedModel --host $LLAMA_SERVER_HOST --port $LLAMA_SERVER_PORT -t "$(nproc)" > ${shQuote(LLAMA_SERVER_LOG)} 2>&1 < /dev/null &
                SERVER_PID="${'$'}!"
                sleep 1
                if kill -0 "${'$'}SERVER_PID" 2>/dev/null; then
                  echo "SERVER_STARTED"
                else
                  echo "SERVER_START_FAILED"
                  tail -n 40 ${shQuote(LLAMA_SERVER_LOG)} || true
                  exit 44
                fi
            """.trimIndent()
            val result = runRemoteCommand(bashCommand(startScript), REMOTE_SHORT_TIMEOUT_MS)
            when {
                result.exitCode == 0 -> {
                    appendLine("[Native LLM] llama-server started on $LLAMA_SERVER_HOST:$LLAMA_SERVER_PORT")
                    setNativeBusy(false, statusMessage = "llama-server running", errorCode = null)
                }
                result.stdout.contains("MODEL_MISSING") -> {
                    appendLine("[Native LLM] model missing: $modelPath")
                    setNativeBusy(false, statusMessage = "Model file missing", errorCode = "MODEL_MISSING")
                }
                result.stdout.contains("SERVER_BINARY_MISSING") -> {
                    appendLine("[Native LLM] llama-server binary missing, run install first")
                    setNativeBusy(false, statusMessage = "llama-server not installed", errorCode = "LLAMA_NOT_INSTALLED")
                }
                else -> {
                    appendLine("[Native LLM] failed to start server")
                    setNativeBusy(false, statusMessage = "Failed to start server", errorCode = "SERVER_START_FAILED")
                }
            }
            refreshNativeLlmStatus()
        }
    }

    fun stopLlamaServer() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "stop llama-server")) return@launch
            setNativeBusy(true, statusMessage = "Stopping llama-server...", errorCode = null)
            runRemoteCommand(
                bashCommand("pkill -x llama-server || true"),
                REMOTE_SHORT_TIMEOUT_MS
            )
            appendLine("[Native LLM] llama-server stopped")
            setNativeBusy(false, statusMessage = "llama-server stopped", errorCode = null)
            refreshNativeLlmStatus()
        }
    }

    fun runLlamaSmokeTest() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "run smoke test")) return@launch
            setNativeBusy(true, statusMessage = "Running smoke test...", errorCode = null)
            val result = runRemoteCommand(
                bashCommand("curl -sS --max-time 10 http://127.0.0.1:8080/health"),
                REMOTE_SHORT_TIMEOUT_MS
            )
            if (result.exitCode == 0 && result.stdout.isNotBlank()) {
                appendLine("[Native LLM] smoke test ok: ${result.stdout.trim()}")
                setNativeBusy(false, statusMessage = "Smoke test passed", errorCode = null)
            } else {
                appendLine("[Native LLM] smoke test failed: ${result.stderr.ifBlank { result.stdout }}")
                setNativeBusy(false, statusMessage = "Smoke test failed", errorCode = "SMOKE_TEST_FAILED")
            }
            refreshNativeLlmStatus()
        }
    }

    fun runLlamaBenchmark() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!ensureSshReady(action = "run benchmark")) return@launch
            val modelPath = _uiState.value.nativeLlm.modelPath
            setNativeBusy(true, statusMessage = "Running llama-bench...", errorCode = null)
            val benchScript = """
                set -euo pipefail
                MODEL=${shQuote(modelPath)}
                if [ ! -f "${'$'}MODEL" ]; then
                  echo "MODEL_MISSING"
                  exit 42
                fi
                LLAMA_BENCH="$(command -v llama-bench || true)"
                if [ -z "${'$'}LLAMA_BENCH" ] && [ -x /opt/llama.cpp/build/bin/llama-bench ]; then
                  LLAMA_BENCH=/opt/llama.cpp/build/bin/llama-bench
                fi
                if [ -z "${'$'}LLAMA_BENCH" ]; then
                  echo "BENCH_BINARY_MISSING"
                  exit 43
                fi
                "${'$'}LLAMA_BENCH" -m "${'$'}MODEL" -p 256 -n 128 -t "$(nproc)"
            """.trimIndent()
            val result = runRemoteCommand(bashCommand(benchScript), REMOTE_SHORT_TIMEOUT_MS * 4)
            if (result.exitCode == 0) {
                val tps = parseTokensPerSec(result.stdout)
                preferencesManager.setVmLlmBenchmark(vmId, tps)
                _uiState.update {
                    it.copy(
                        nativeLlm = it.nativeLlm.copy(
                            lastBenchTokensPerSec = tps,
                            lastBenchAt = System.currentTimeMillis()
                        )
                    )
                }
                appendLine("[Native LLM] benchmark complete")
                result.stdout.lines().takeLast(40).forEach { appendLine(it) }
                if (tps != null) {
                    appendLine("[Native LLM] parsed throughput: ${"%.2f".format(tps)} tok/s")
                }
                setNativeBusy(false, statusMessage = "Benchmark complete", errorCode = null)
            } else {
                val msg = if (result.stdout.contains("MODEL_MISSING")) "Model file missing" else "Benchmark failed"
                appendLine("[Native LLM] benchmark failed: ${result.stderr.ifBlank { result.stdout }}")
                setNativeBusy(false, statusMessage = msg, errorCode = "BENCH_FAILED")
            }
            refreshNativeLlmStatus()
        }
    }

    fun refreshNativeLlmStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.connectionMode != ConnectionMode.SSH) {
                _uiState.update {
                    it.copy(
                        nativeLlm = it.nativeLlm.copy(
                            readiness = NativeLlmReadiness.UNKNOWN,
                            serverRunning = false
                        )
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(nativeLlm = it.nativeLlm.copy(readiness = NativeLlmReadiness.CHECKING))
            }

            val modelPath = _uiState.value.nativeLlm.modelPath
            val checkScript = """
                set +e
                BIN_OK=0
                MODEL_OK=0
                SERVER_RUNNING=0
                if command -v llama-server >/dev/null 2>&1 || [ -x /opt/llama.cpp/build/bin/llama-server ]; then BIN_OK=1; fi
                if [ -f ${shQuote(modelPath)} ]; then MODEL_OK=1; fi
                if pgrep -x llama-server >/dev/null 2>&1; then SERVER_RUNNING=1; fi
                echo "BIN_OK=${'$'}BIN_OK"
                echo "MODEL_OK=${'$'}MODEL_OK"
                echo "SERVER_RUNNING=${'$'}SERVER_RUNNING"
                echo "STATUS_OK=1"
            """.trimIndent()
            val result = runRemoteCommand(bashCommand(checkScript), REMOTE_SHORT_TIMEOUT_MS)
            if (result.exitCode != 0 || !result.stdout.contains("STATUS_OK=1")) {
                _uiState.update {
                    it.copy(
                        nativeLlm = it.nativeLlm.copy(
                            readiness = NativeLlmReadiness.UNKNOWN,
                            serverRunning = false,
                            statusMessage = "Status check failed",
                            lastErrorCode = "STATUS_CHECK_FAILED"
                        )
                    )
                }
                return@launch
            }
            val binOk = result.stdout.contains("BIN_OK=1")
            val modelOk = result.stdout.contains("MODEL_OK=1")
            val serverRunning = result.stdout.contains("SERVER_RUNNING=1")
            val readiness = if (binOk && modelOk) NativeLlmReadiness.READY else NativeLlmReadiness.NOT_READY
            _uiState.update {
                it.copy(
                    nativeLlm = it.nativeLlm.copy(
                        readiness = readiness,
                        serverRunning = serverRunning,
                        statusMessage = when {
                            serverRunning && !modelOk -> "llama-server running (different model path)"
                            serverRunning -> "llama-server running"
                            !binOk -> "llama.cpp not installed"
                            !modelOk -> "Model file missing"
                            else -> "Ready"
                        },
                        lastErrorCode = when {
                            serverRunning -> null
                            !binOk -> "LLAMA_NOT_INSTALLED"
                            !modelOk -> "MODEL_MISSING"
                            else -> null
                        }
                    )
                )
            }
        }
    }

    private suspend fun ensureSshReady(action: String): Boolean {
        if (_uiState.value.connectionMode != ConnectionMode.SSH || sshSession?.isConnected != true) {
            appendLine("[Native LLM] cannot $action: SSH not connected")
            _uiState.update {
                it.copy(
                    nativeLlm = it.nativeLlm.copy(
                        statusMessage = "SSH not connected",
                        lastErrorCode = "SSH_UNREACHABLE"
                    )
                )
            }
            return false
        }
        return true
    }

    private data class RemoteCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private suspend fun runRemoteCommand(command: String, timeoutMs: Long): RemoteCommandResult {
        val session = sshSession ?: return RemoteCommandResult(-1, "", "SSH session unavailable")
        var channel: ChannelExec? = null
        return try {
            channel = session.openChannel("exec") as ChannelExec
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            channel.setCommand(command)
            channel.setInputStream(null)
            channel.setOutputStream(stdout)
            channel.setErrStream(stderr)
            channel.connect(SSH_CONNECT_TIMEOUT)

            val started = System.currentTimeMillis()
            while (!channel.isClosed) {
                delay(100)
                if (System.currentTimeMillis() - started > timeoutMs) {
                    return RemoteCommandResult(-1, stdout.toString(), "timeout after ${timeoutMs}ms")
                }
            }
            val exit = channel.exitStatus
            RemoteCommandResult(exit, stdout.toString(), stderr.toString())
        } catch (e: Exception) {
            RemoteCommandResult(-1, "", e.message ?: "remote command failed")
        } finally {
            try { channel?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) {
                    cursor.getString(nameIndex)
                } else null
            } ?: uri.lastPathSegment
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun resolveContentSize(uri: Uri): Long? {
        return try {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst() && sizeIndex >= 0) {
                    cursor.getLong(sizeIndex)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun setNativeBusy(
        isBusy: Boolean,
        statusMessage: String? = null,
        readiness: NativeLlmReadiness? = null,
        errorCode: String? = null,
        uploadProgress: Int? = null
    ) {
        _uiState.update {
            it.copy(
                nativeLlm = it.nativeLlm.copy(
                    isBusy = isBusy,
                    statusMessage = statusMessage ?: it.nativeLlm.statusMessage,
                    readiness = readiness ?: it.nativeLlm.readiness,
                    lastErrorCode = errorCode,
                    uploadProgressPercent = uploadProgress
                )
            )
        }
    }

    private fun parseTokensPerSec(output: String): Double? {
        val regexes = listOf(
            Regex("""([0-9]+(?:\.[0-9]+)?)\s*tokens/s""", RegexOption.IGNORE_CASE),
            Regex("""([0-9]+(?:\.[0-9]+)?)\s*tok/s""", RegexOption.IGNORE_CASE),
            Regex("""t/s[^0-9]*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
        )
        for (regex in regexes) {
            val value = regex.findAll(output)
                .mapNotNull { it.groupValues.getOrNull(1)?.toDoubleOrNull() }
                .lastOrNull()
            if (value != null) return value
        }
        return null
    }

    private fun shQuote(value: String): String {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    private fun bashCommand(script: String): String {
        return "/bin/bash -lc ${shQuote(script)}"
    }

    fun stopVM() {
        viewModelScope.launch {
            vmEngine.stopVM(vmId)
            _uiState.update { it.copy(vmStatus = VMStatus.STOPPED) }
        }
    }

    private fun appendLine(line: String) {
        _uiState.update { state ->
            val lines = state.outputLines.toMutableList()
            lines.add(line)
            if (lines.size > maxLines) {
                lines.removeAt(0)
            }
            state.copy(outputLines = lines)
        }
    }

    private suspend fun refreshRuntimeDiagnostics(
        attempt: Int? = null,
        ipDiscovery: DiagnosticStep? = null,
        ssh: DiagnosticStep? = null,
        detail: String? = null
    ): VMStatus {
        val persistedStatus = vmRepository.getVMById(vmId)?.status ?: VMStatus.STOPPED
        val runtimeStatus = vmEngine.getVMStatus(vmId)
        val effectiveStatus = if (runtimeStatus != VMStatus.STOPPED) runtimeStatus else persistedStatus
        val tapIp = vmEngine.getHostAvfIp()

        _uiState.update { state ->
            state.copy(
                vmStatus = effectiveStatus,
                startupDiagnostics = state.startupDiagnostics.copy(
                    vmRuntimeStatus = effectiveStatus,
                    hostTapIp = tapIp,
                    attempt = attempt ?: state.startupDiagnostics.attempt,
                    ipDiscovery = ipDiscovery ?: state.startupDiagnostics.ipDiscovery,
                    ssh = ssh ?: state.startupDiagnostics.ssh,
                    detail = detail ?: state.startupDiagnostics.detail
                )
            )
        }

        return effectiveStatus
    }

    private fun shortMessage(message: String?): String {
        if (message.isNullOrBlank()) return "unknown error"
        return message.replace('\n', ' ').take(140)
    }

    override fun onCleared() {
        super.onCleared()
        readerJob?.cancel()
        // Console cleanup
        try { consoleWriter?.close() } catch (_: Exception) {}
        try { consoleOutputPfd?.close() } catch (_: Exception) {}
        // SSH cleanup
        try { sshChannel?.disconnect() } catch (_: Exception) {}
        try { sshSession?.disconnect() } catch (_: Exception) {}
    }
}
