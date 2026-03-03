package com.hyperdroid.llm

import android.util.Log
import com.hyperdroid.data.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HostLlmBridgeServer @Inject constructor() {

    companion object {
        private const val TAG = "HostLlmBridgeServer"
        private const val MAX_REQUEST_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
    }

    data class Status(
        val isRunning: Boolean,
        val port: Int? = null,
        val upstreamUrl: String? = null
    )

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientExecutor = Executors.newCachedThreadPool()

    @Volatile private var isRunning = false
    @Volatile private var activeConfig: PreferencesManager.HostLlmBridgeConfig? = null
    private var serverSocket: ServerSocket? = null

    private class RequestTooLargeException(message: String) : IllegalArgumentException(message)

    fun status(): Status {
        val config = activeConfig
        return Status(
            isRunning = isRunning,
            port = config?.port,
            upstreamUrl = config?.upstreamUrl
        )
    }

    fun start(config: PreferencesManager.HostLlmBridgeConfig): Result<Unit> {
        synchronized(this) {
            if (isRunning) return Result.success(Unit)

            if (config.port !in 1024..65535) {
                return Result.failure(IllegalArgumentException("Bridge port must be 1024-65535"))
            }
            if (config.upstreamUrl.isBlank()) {
                return Result.failure(IllegalArgumentException("Upstream URL is required"))
            }
            if (config.token.isBlank()) {
                return Result.failure(IllegalArgumentException("Bridge bearer token is required"))
            }

            return try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("0.0.0.0", config.port))
                serverSocket = socket
                activeConfig = config
                isRunning = true

                scope.launch {
                    acceptLoop(socket)
                }

                Log.i(TAG, "Bridge started on 0.0.0.0:${config.port} -> ${config.upstreamUrl}")
                Result.success(Unit)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start bridge", e)
                Result.failure(e)
            }
        }
    }

    fun stop() {
        synchronized(this) {
            if (!isRunning) return
            isRunning = false
            try {
                serverSocket?.close()
            } catch (_: Exception) {
            } finally {
                serverSocket = null
                activeConfig = null
            }
            Log.i(TAG, "Bridge stopped")
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (isRunning && !socket.isClosed) {
            try {
                val client = socket.accept()
                clientExecutor.execute {
                    handleClient(client)
                }
            } catch (e: SocketException) {
                if (isRunning) {
                    Log.w(TAG, "Socket exception in accept loop: ${e.message}")
                }
                break
            } catch (e: Exception) {
                if (isRunning) {
                    Log.w(TAG, "Unexpected accept loop error", e)
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val config = activeConfig ?: return
        socket.soTimeout = 30_000
        socket.use { s ->
            try {
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(s.getOutputStream())
                val request = readRequest(input) ?: return

                if (request.target == "/health" && request.method == "GET") {
                    writeResponse(
                        output = output,
                        statusCode = 200,
                        reason = "OK",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = """{"status":"ok"}""".toByteArray()
                    )
                    return
                }

                if (!isAuthorized(request.headers["authorization"], config.token)) {
                    writeResponse(
                        output = output,
                        statusCode = 401,
                        reason = "Unauthorized",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = """{"error":"missing or invalid bearer token"}""".toByteArray()
                    )
                    return
                }

                forwardToUpstream(request, config, output)
            } catch (e: RequestTooLargeException) {
                Log.w(TAG, "Request rejected: ${e.message}")
                try {
                    val output = BufferedOutputStream(s.getOutputStream())
                    writeResponse(
                        output = output,
                        statusCode = 413,
                        reason = "Payload Too Large",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = """{"error":"payload too large","detail":"${e.message ?: "unknown"}"}"""
                            .toByteArray()
                    )
                } catch (_: Exception) {
                }
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Invalid request: ${e.message}")
                try {
                    val output = BufferedOutputStream(s.getOutputStream())
                    writeResponse(
                        output = output,
                        statusCode = 400,
                        reason = "Bad Request",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = """{"error":"bad request","detail":"${e.message ?: "unknown"}"}"""
                            .toByteArray()
                    )
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                Log.w(TAG, "Request handling failed: ${e.message}")
                try {
                    val output = BufferedOutputStream(s.getOutputStream())
                    writeResponse(
                        output = output,
                        statusCode = 502,
                        reason = "Bad Gateway",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = """{"error":"bridge failure","detail":"${e.message ?: "unknown"}"}"""
                            .toByteArray()
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun forwardToUpstream(
        request: HttpRequest,
        config: PreferencesManager.HostLlmBridgeConfig,
        output: BufferedOutputStream
    ) {
        val upstreamUrl = buildUpstreamUrl(config.upstreamUrl, request.target)
        val connection = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = request.method
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 120_000
            doInput = true
        }

        val skipRequestHeaders = setOf(
            "host",
            "content-length",
            "connection",
            "keep-alive",
            "proxy-connection",
            "authorization"
        )

        request.headers.forEach { (key, value) ->
            if (key in skipRequestHeaders) return@forEach
            connection.setRequestProperty(key, value)
        }

        if (config.upstreamBearerToken.isNotBlank()) {
            connection.setRequestProperty("Authorization", "Bearer ${config.upstreamBearerToken}")
        }

        if (request.body.isNotEmpty()) {
            connection.doOutput = true
            connection.outputStream.use { out ->
                out.write(request.body)
            }
        }

        try {
            val statusCode = connection.responseCode
            val reason = connection.responseMessage ?: "OK"
            val responseBodyStream = try {
                connection.inputStream
            } catch (_: IOException) {
                connection.errorStream
            }

            val contentLength = connection.getHeaderFieldLong("Content-Length", -1L)
                .takeIf { it >= 0L }
            if (contentLength != null && contentLength > MAX_RESPONSE_BODY_BYTES) {
                throw RequestTooLargeException(
                    "upstream response exceeds $MAX_RESPONSE_BODY_BYTES bytes"
                )
            }

            val responseHeaders = linkedMapOf<String, String>()
            connection.headerFields?.forEach { (key, values) ->
                if (key == null || values.isNullOrEmpty()) return@forEach
                if (key.equals("Transfer-Encoding", ignoreCase = true)) return@forEach
                if (key.equals("Connection", ignoreCase = true)) return@forEach
                if (key.equals("Content-Length", ignoreCase = true)) return@forEach
                responseHeaders[key] = values.joinToString(", ")
            }

            val shouldChunk = contentLength == null
            writeResponseHeaders(
                output = output,
                statusCode = statusCode,
                reason = reason,
                headers = responseHeaders,
                contentLength = if (shouldChunk) null else contentLength
            )

            responseBodyStream?.use { bodyStream ->
                if (shouldChunk) {
                    streamChunked(bodyStream, output)
                } else {
                    streamFixedLength(bodyStream, output, contentLength!!)
                }
            } ?: run {
                if (shouldChunk) {
                    output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                }
            }
            output.flush()
        } finally {
            connection.disconnect()
        }
    }

    private fun buildUpstreamUrl(baseUrl: String, requestTarget: String): String {
        val normalizedBase = baseUrl.trim().trimEnd('/')
        val normalizedTarget = if (requestTarget.startsWith("/")) requestTarget else "/$requestTarget"
        return normalizedBase + normalizedTarget
    }

    private fun isAuthorized(authHeader: String?, token: String): Boolean {
        if (authHeader == null) return false
        return authHeader.trim() == "Bearer $token"
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readAsciiLine(input) ?: return null
        if (requestLine.isBlank()) return null

        val parts = requestLine.split(" ", limit = 3)
        if (parts.size < 3) return null

        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = linkedMapOf<String, String>()

        while (true) {
            val line = readAsciiLine(input) ?: return null
            if (line.isBlank()) break
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            headers[key] = value
        }

        val contentLengthRaw = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLengthRaw < 0) {
            throw IllegalArgumentException("invalid Content-Length")
        }
        if (contentLengthRaw > MAX_REQUEST_BODY_BYTES) {
            throw RequestTooLargeException("request body exceeds $MAX_REQUEST_BODY_BYTES bytes")
        }
        val contentLength = contentLengthRaw
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read == -1) break
            offset += read
        }

        return HttpRequest(
            method = method,
            target = target,
            headers = headers,
            body = body.copyOf(offset)
        )
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_HEADER_LINE_BYTES) {
                    throw IllegalArgumentException("header line too long")
                }
                out.write(b)
            }
        }
        return out.toString(Charsets.US_ASCII.name())
    }

    private fun writeResponseHeaders(
        output: BufferedOutputStream,
        statusCode: Int,
        reason: String,
        headers: Map<String, String>,
        contentLength: Long?
    ) {
        val headerBuilder = StringBuilder()
        headerBuilder.append("HTTP/1.1 $statusCode $reason\r\n")
        headers.forEach { (key, value) ->
            headerBuilder.append("$key: $value\r\n")
        }
        if (contentLength != null) {
            headerBuilder.append("Content-Length: $contentLength\r\n")
        } else {
            headerBuilder.append("Transfer-Encoding: chunked\r\n")
        }
        headerBuilder.append("Connection: close\r\n")
        headerBuilder.append("\r\n")
        output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun streamFixedLength(
        input: InputStream,
        output: BufferedOutputStream,
        expectedLength: Long
    ) {
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read.toLong()
            output.write(buffer, 0, read)
        }
        if (total < expectedLength) {
            Log.w(TAG, "Upstream response ended early: expected=$expectedLength actual=$total")
        }
    }

    private fun streamChunked(input: InputStream, output: BufferedOutputStream) {
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(read.toString(16).toByteArray(Charsets.US_ASCII))
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
            output.write(buffer, 0, read)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun writeResponse(
        output: BufferedOutputStream,
        statusCode: Int,
        reason: String,
        headers: Map<String, String>,
        body: ByteArray
    ) {
        val headerBuilder = StringBuilder()
        headerBuilder.append("HTTP/1.1 $statusCode $reason\r\n")
        headers.forEach { (key, value) ->
            headerBuilder.append("$key: $value\r\n")
        }
        headerBuilder.append("Content-Length: ${body.size}\r\n")
        headerBuilder.append("Connection: close\r\n")
        headerBuilder.append("\r\n")

        output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    fun shutdown() {
        stop()
        scope.cancel()
        clientExecutor.shutdownNow()
    }
}
