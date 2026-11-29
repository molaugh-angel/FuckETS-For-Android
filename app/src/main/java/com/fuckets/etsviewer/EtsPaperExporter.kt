package com.fuckets.etsviewer

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs inside com.ets100.secondary when the LSPosed module is enabled.
 *
 * The target app's AndroidKeyStore key cannot be accessed by a standalone APK.
 * This exporter therefore invokes the target app's own paper reader, then sends
 * decrypted text to the viewer's loopback-only foreground receiver.
 */
object EtsPaperExporter {

    private const val ENCRYPTED_HEADER = "ETSTXT01"
    private const val ENCRYPTED_MARKER = ".ets_text_encrypted_v1"
    private const val THROTTLE_MS = 20_000L

    private val textExtensions = setOf("json", "jason", "txt", "ctrl")
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastAttemptAt = 0L

    data class Result(
        val decrypted: Int,
        val copied: Int,
        val failed: Int,
        val source: String?,
        val error: String?
    )

    fun requestExport(context: Context, targetClassLoader: ClassLoader) {
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < THROTTLE_MS) return
        if (!running.compareAndSet(false, true)) return
        lastAttemptAt = now

        Thread({
            try {
                val result = exportNow(context.applicationContext, targetClassLoader)
                android.util.Log.i(
                    "ETSViewerExporter",
                    "export finished: decrypted=${result.decrypted}, " +
                        "copied=${result.copied}, failed=${result.failed}, " +
                        "source=${result.source}, error=${result.error}",
                )
                if (result.error != null) {
                    // A failed attempt often means the viewer's receiver was not
                    // up yet. The next Activity resume should be allowed to retry.
                    lastAttemptAt = 0L
                }
            } catch (error: Throwable) {
                android.util.Log.e("ETSViewerExporter", "export crashed", error)
            } finally {
                running.set(false)
            }
        }, "ETS-paper-export").apply {
            isDaemon = true
            start()
        }
    }

    fun exportNow(context: Context, targetClassLoader: ClassLoader): Result {
        val resolved = resolveSource(context)
        if (resolved == null) {
            return Result(0, 0, 0, null, "no paper source directory found")
        }
        val (sourceRoot, encryptedSource) = resolved

        val begin = httpPost("/begin", ByteArray(0))
        if (!begin.first) {
            return Result(
                0,
                0,
                0,
                sourceRoot.absolutePath,
                "viewer receiver unavailable: ${begin.second}",
            )
        }

        val decryptor = if (encryptedSource) resolveDecryptor(targetClassLoader) else null
        var decrypted = 0
        var copied = 0
        var failed = 0
        var encryptedSeen = false
        var completed = false

        try {
            val packages = sourceRoot.listFiles()
                ?.filter { it.isDirectory && !it.isSymbolicLink() }
                ?.filter { it.name != "common" && !it.name.startsWith(".") }
                ?.sortedBy { it.name }
                .orEmpty()

            for (packageDir in packages) {
                val encryptedPackage =
                    encryptedSource && File(packageDir, ENCRYPTED_MARKER).isFile
                var packageHadFile = false

                packageDir.walkTopDown()
                    .onEnter { !it.isSymbolicLink() }
                    .filter { it.isFile && isTextCandidate(it) }
                    .forEach { source ->
                        packageHadFile = true
                        val relative = source.relativeTo(packageDir).invariantSeparatorsPath
                        try {
                            val encrypted = encryptedSource &&
                                (encryptedPackage || hasEncryptedHeader(source))
                            encryptedSeen = encryptedSeen || encrypted
                            val text = if (encrypted) {
                                if (decryptor == null) {
                                    throw IllegalStateException("target paper decryptor was not found")
                                }
                                decryptor.invoke(source)
                                    ?: throw IllegalStateException("decryptor returned null")
                            } else {
                                source.readText(StandardCharsets.UTF_8)
                            }

                            if (!sendText(packageDir.name, relative, text)) {
                                throw IllegalStateException("viewer rejected $relative")
                            }
                            if (encrypted) decrypted++ else copied++
                            android.util.Log.d("ETSViewerExporter", "sent ${packageDir.name}/$relative")
                        } catch (error: Throwable) {
                            failed++
                            android.util.Log.e(
                                "ETSViewerExporter",
                                "failed to export ${source.absolutePath}",
                                error,
                            )
                        }
                    }

                if (packageHadFile) {
                    val meta = JSONObject()
                        .put("timestamp", packageDir.lastModified() / 1000L)
                        .toString()
                    if (
                        !sendText(
                            packageDir.name,
                            PaperIngestService.SOURCE_META_FILE,
                            meta,
                        )
                    ) {
                        failed++
                    }
                }
            }

            val shouldCommit =
                decrypted + copied > 0 &&
                    failed == 0 &&
                    !(encryptedSeen && decryptor == null)
            if (shouldCommit) {
                val status = JSONObject()
                    .put("source", sourceRoot.absolutePath)
                    .put("encrypted_source", encryptedSource)
                    .put("decrypted", decrypted)
                    .put("copied", copied)
                    .toString()
                completed = httpPost(
                    "/commit",
                    status.toByteArray(StandardCharsets.UTF_8),
                ).first
                if (!completed) {
                    failed++
                }
            }

            if (!completed) {
                httpPost("/abort", ByteArray(0))
            }
            val error = when {
                decryptor == null && encryptedSeen -> "decryptor not found"
                failed > 0 -> "$failed file(s) failed"
                decrypted + copied == 0 -> "no text files found"
                else -> null
            }
            return Result(decrypted, copied, failed, sourceRoot.absolutePath, error)
        } catch (error: Throwable) {
            try {
                httpPost("/abort", ByteArray(0))
            } catch (_: Throwable) {
                // Best-effort rollback; the next begin also clears stale staging.
            }
            return Result(decrypted, copied, failed, sourceRoot.absolutePath, error.toString())
        }
    }

    private fun resolveSource(context: Context): Pair<File, Boolean>? {
        val privateRoot = File(context.filesDir, "papers")
        if (privateRoot.listFiles()?.any { it.isDirectory } == true) {
            return privateRoot to true
        }
        val externalRoot = context.getExternalFilesDir(null) ?: return null
        val legacyRoot = File(externalRoot, "Download/ETS_SECONDARY/resource")
        if (legacyRoot.listFiles()?.any { it.isDirectory } == true) {
            return legacyRoot to false
        }
        return null
    }

    private fun sendText(
        group: String,
        relativePath: String,
        text: String,
    ): Boolean {
        val path = "/file?group=${encode(group)}&path=${encode(relativePath)}"
        val result = httpPost(path, text.toByteArray(StandardCharsets.UTF_8))
        if (!result.first) {
            android.util.Log.e(
                "ETSViewerExporter",
                "receiver write failed: $group/$relativePath: ${result.second}",
            )
        }
        return result.first
    }

    private fun httpPost(path: String, body: ByteArray): Pair<Boolean, String> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("http://127.0.0.1:${PaperIngestService.PORT}$path")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 30_000
                doOutput = true
                useCaches = false
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("X-FuckETS-Token", PaperIngestService.TOKEN)
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val response = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            (code in 200..299) to response
        } catch (error: Throwable) {
            false to error.toString()
        } finally {
            connection?.disconnect()
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun isTextCandidate(file: File): Boolean {
        if (file.name.equals("paper.res", ignoreCase = true)) return true
        return file.extension.lowercase() in textExtensions
    }

    private fun hasEncryptedHeader(file: File): Boolean {
        if (!file.isFile || file.length() < ENCRYPTED_HEADER.length) return false
        return try {
            file.inputStream().buffered().use { input ->
                val bytes = ByteArray(ENCRYPTED_HEADER.length)
                var offset = 0
                while (offset < bytes.size) {
                    val read = input.read(bytes, offset, bytes.size - offset)
                    if (read < 0) return false
                    offset += read
                }
                bytes.toString(StandardCharsets.US_ASCII) == ENCRYPTED_HEADER
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveDecryptor(classLoader: ClassLoader): ((File) -> String?)? {
        val classes = listOf(
            "com.ets100.secondary.security.paper.k",
            "com.ets100.secondary.security.paper.PaperTextFiles",
        )
        val methods = listOf("a", "m63a", "readEncryptedText", "readText")

        for (className in classes) {
            val cls = try {
                Class.forName(className, false, classLoader)
            } catch (_: Throwable) {
                continue
            }
            for (methodName in methods) {
                val method = cls.declaredMethods.firstOrNull {
                    it.name == methodName &&
                        it.parameterCount == 1 &&
                        File::class.java.isAssignableFrom(it.parameterTypes[0])
                } ?: continue

                try {
                    method.isAccessible = true
                    val receiver = if (Modifier.isStatic(method.modifiers)) {
                        null
                    } else {
                        cls.declaredFields.firstOrNull {
                            Modifier.isStatic(it.modifiers) && it.name == "INSTANCE"
                        }?.apply { isAccessible = true }?.get(null)
                    }
                    return { file -> method.invoke(receiver, file)?.toString() }
                } catch (error: Throwable) {
                    android.util.Log.w(
                        "ETSViewerExporter",
                        "cannot bind $className.$methodName",
                        error,
                    )
                }
            }
        }
        return null
    }

    private fun File.isSymbolicLink(): Boolean = try {
        java.nio.file.Files.isSymbolicLink(toPath())
    } catch (_: Throwable) {
        false
    }
}
