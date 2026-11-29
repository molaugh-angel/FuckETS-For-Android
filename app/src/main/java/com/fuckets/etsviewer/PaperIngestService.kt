package com.fuckets.etsviewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only receiver for the LSPosed hook.
 *
 * ContentProvider resolution is subject to the target app's package visibility,
 * which we cannot change for an already-installed APK. A loopback socket is not:
 * the ETS process streams files to this foreground service over 127.0.0.1, and
 * the viewer owns and publishes the decrypted mirror atomically.
 */
class PaperIngestService : Service() {

    companion object {
        const val PORT = 38121
        const val TOKEN = "ets-viewer-loopback-v1-c9f4587e"
        const val ACTION_STOP = "com.fuckets.etsviewer.action.STOP_INGEST"

        const val MIRROR_DIR = "papers_plain"
        const val SOURCE_META_FILE = ".ets_source_meta.json"
        const val STATUS_FILE = "_export_status.json"

        private const val CHANNEL_ID = "paper_ingest"
        private const val NOTIFICATION_ID = 38121
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 32L * 1024 * 1024
    }

    private val running = AtomicBoolean(false)
    private val transactionLock = Any()
    private var transactionActive = false
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    private val mirrorRoot: File
        get() = File(filesDir, MIRROR_DIR)

    private val stagingRoot: File
        get() = File(filesDir, ".$MIRROR_DIR.preparing")

    private val backupRoot: File
        get() = File(filesDir, ".$MIRROR_DIR.backup")

    override fun onCreate() {
        super.onCreate()
        recoverMirror()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, notification())
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverThread?.interrupt()
        synchronized(transactionLock) {
            transactionActive = false
            stagingRoot.deleteRecursively()
        }
        super.onDestroy()
    }

    private fun recoverMirror() {
        stagingRoot.deleteRecursively()
        if (!mirrorRoot.exists() && backupRoot.exists()) {
            backupRoot.renameTo(mirrorRoot)
        } else {
            backupRoot.deleteRecursively()
        }
    }

    private fun startServer() {
        if (!running.compareAndSet(false, true)) return
        serverThread = Thread({
            try {
                ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1")).use { server ->
                    serverSocket = server
                    while (running.get()) {
                        val client = try {
                            server.accept()
                        } catch (_: SocketException) {
                            break
                        }
                        Thread({ handleClient(client) }, "paper-ingest-client").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
            } catch (error: Throwable) {
                android.util.Log.e("PaperIngestService", "local receiver stopped", error)
                stopSelf()
            } finally {
                running.set(false)
            }
        }, "paper-ingest-server").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30_000
            try {
                val request = readRequest(BufferedInputStream(client.getInputStream()))
                    ?: return respond(client.getOutputStream(), 400, "bad request")
                val response = route(request)
                respond(
                    client.getOutputStream(),
                    response.first,
                    response.second,
                )
            } catch (error: Throwable) {
                android.util.Log.e("PaperIngestService", "request failed", error)
                try {
                    respond(client.getOutputStream(), 500, "error")
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun route(request: Request): Pair<Int, String> {
        if (request.headers["x-fuckets-token"] != TOKEN) {
            return 403 to "forbidden"
        }
        return when (request.path) {
            "/begin" -> beginExport()
            "/file" -> receiveFile(request)
            "/commit" -> commitExport(request.body)
            "/abort" -> abortExport()
            "/ping" -> 200 to "ok"
            else -> 404 to "not found"
        }
    }

    private fun beginExport(): Pair<Int, String> = synchronized(transactionLock) {
        stagingRoot.deleteRecursively()
        transactionActive = stagingRoot.mkdirs()
        if (transactionActive) 200 to "ok" else 500 to "cannot create staging"
    }

    private fun receiveFile(request: Request): Pair<Int, String> =
        synchronized(transactionLock) {
            if (!transactionActive) return 409 to "no active export"
            if (request.method != "POST") return 405 to "POST required"
            val group = request.query["group"]
            val relative = request.query["path"]
            if (group.isNullOrBlank() || relative.isNullOrBlank()) {
                return 400 to "missing group/path"
            }
            if (!isSafeComponent(group) || !isSafeRelativePath(relative)) {
                return 400 to "unsafe path"
            }
            try {
                val root = stagingRoot.canonicalFile
                val destination = File(root, "$group/$relative").canonicalFile
                if (!destination.path.startsWith(root.path + File.separator)) {
                    return 400 to "path escape"
                }
                destination.parentFile?.mkdirs()
                destination.writeBytes(request.body)
                200 to "ok"
            } catch (error: Throwable) {
                android.util.Log.e("PaperIngestService", "write failed", error)
                500 to "write failed"
            }
        }

    private fun commitExport(body: ByteArray): Pair<Int, String> =
        synchronized(transactionLock) {
            if (!transactionActive) return 409 to "no active export"
            transactionActive = false
            val status = try {
                JSONObject(String(body, StandardCharsets.UTF_8))
                    .put("received_at", System.currentTimeMillis())
                    .toString(2)
            } catch (_: Throwable) {
                JSONObject()
                    .put("received_at", System.currentTimeMillis())
                    .toString(2)
            }
            try {
                File(stagingRoot, STATUS_FILE).writeText(status, StandardCharsets.UTF_8)
                backupRoot.deleteRecursively()
                val hadPrevious = mirrorRoot.exists()
                if (hadPrevious && !mirrorRoot.renameTo(backupRoot)) {
                    throw IllegalStateException("cannot back up previous mirror")
                }
                if (!stagingRoot.renameTo(mirrorRoot)) {
                    if (hadPrevious) backupRoot.renameTo(mirrorRoot)
                    throw IllegalStateException("cannot publish new mirror")
                }
                backupRoot.deleteRecursively()
                200 to "ok"
            } catch (error: Throwable) {
                stagingRoot.deleteRecursively()
                if (!mirrorRoot.exists() && backupRoot.exists()) {
                    backupRoot.renameTo(mirrorRoot)
                }
                500 to "commit failed"
            }
        }

    private fun abortExport(): Pair<Int, String> = synchronized(transactionLock) {
        transactionActive = false
        stagingRoot.deleteRecursively()
        200 to "ok"
    }

    private fun readRequest(input: InputStream): Request? {
        var total = 0
        val headerBytes = ArrayList<Byte>()
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (true) {
            val value = input.read()
            if (value < 0) return null
            headerBytes += value.toByte()
            total++
            if (total > MAX_HEADER_BYTES) return null
            if (
                headerBytes.size >= 4 &&
                headerBytes[headerBytes.size - 4] == terminator[0] &&
                headerBytes[headerBytes.size - 3] == terminator[1] &&
                headerBytes[headerBytes.size - 2] == terminator[2] &&
                headerBytes[headerBytes.size - 1] == terminator[3]
            ) {
                break
            }
        }

        val lines = headerBytes
            .toByteArray()
            .toString(StandardCharsets.US_ASCII)
            .split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val rawTarget = requestLine[1]
        val target = rawTarget.substringBefore('#')
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        val headers = lines.drop(1)
            .mapNotNull {
                val separator = it.indexOf(':')
                if (separator <= 0) null
                else it.substring(0, separator).trim().lowercase() to it.substring(separator + 1).trim()
            }
            .toMap()
        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        if (length < 0L || length > MAX_BODY_BYTES) return null
        val body = ByteArray(length.toInt())
        var offset = 0
        while (offset < body.size) {
            val read = input.read(body, offset, body.size - offset)
            if (read < 0) return null
            offset += read
        }
        return Request(method, path, query, headers, body)
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&')
            .filter { it.isNotBlank() }
            .mapNotNull {
                val separator = it.indexOf('=')
                if (separator < 0) null
                else URLDecoder.decode(it.substring(0, separator), "UTF-8") to
                    URLDecoder.decode(it.substring(separator + 1), "UTF-8")
            }
            .toMap()

    private fun respond(output: OutputStream, code: Int, message: String) {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code ${if (code == 200) "OK" else "ERROR"}\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        output.write(head)
        output.write(body)
        output.flush()
    }

    private fun isSafeComponent(value: String): Boolean =
        value.isNotBlank() &&
            value != "." &&
            value != ".." &&
            !value.contains('/') &&
            !value.contains('\\') &&
            !value.contains('\u0000')

    private fun isSafeRelativePath(value: String): Boolean =
        value.replace('\\', '/')
            .split('/')
            .let { parts -> parts.isNotEmpty() && parts.none { it.isBlank() || it == "." || it == ".." } }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "作业导出",
                NotificationManager.IMPORTANCE_LOW,
            )
        )
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("正在接收新版作业")
            .setContentText("仅接受 ETS 进程通过本机回环发送的解密文本")
            .setOngoing(true)
            .build()
    }

    private data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    )
}
