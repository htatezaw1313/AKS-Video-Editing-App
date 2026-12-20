package com.aks.videoeditor

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class LocalMediaServer(private val context: Context) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val uriMap = ConcurrentHashMap<String, Uri>()
    @Volatile
    private var running = false

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun start() {
        if (running) return
        running = true
        serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        executor.execute {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun registerUri(uri: Uri): String {
        val id = UUID.randomUUID().toString().replace("-", "")
        uriMap[id] = uri
        return id
    }

    fun getUrlForId(id: String): String = "http://127.0.0.1:$port/media/$id"

    fun getFileName(uri: Uri): String {
        var name = "video.mp4"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    name = c.getString(idx) ?: name
                }
            }
        } catch (_: Exception) {}
        return name
    }

    fun getFileSize(uri: Uri): Long {
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) {
                    val s = c.getLong(idx)
                    if (s > 0) return s
                }
            }
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0) return afd.length
            }
        } catch (_: Exception) {}
        return -1L
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")

            var rangeHeader: String? = null
            var line = reader.readLine()
            while (!line.isNullOrEmpty()) {
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
                line = reader.readLine()
            }

            if (!path.startsWith("/media/")) {
                send404(socket)
                return
            }
            val id = path.removePrefix("/media/")
            val uri = uriMap[id] ?: run {
                send404(socket)
                return
            }

            val mime = context.contentResolver.getType(uri) ?: "video/mp4"
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: run {
                send404(socket)
                return
            }

            pfd.use { fd ->
                val totalSize = fd.statSize.takeIf { it > 0 } ?: getFileSize(uri)
                if (totalSize <= 0) {
                    send404(socket)
                    return
                }

                var start = 0L
                var end = totalSize - 1L
                var isPartial = false

                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(",")
                    val dashIdx = rangeSpec.indexOf('-')
                    if (dashIdx >= 0) {
                        val sPart = rangeSpec.substring(0, dashIdx).trim()
                        val ePart = rangeSpec.substring(dashIdx + 1).trim()
                        if (sPart.isNotEmpty()) {
                            start = sPart.toLongOrNull() ?: 0L
                            end = if (ePart.isNotEmpty()) (ePart.toLongOrNull() ?: (totalSize - 1L)) else (totalSize - 1L)
                        } else if (ePart.isNotEmpty()) {
                            val suffix = ePart.toLongOrNull() ?: 0L
                            start = (totalSize - suffix).coerceAtLeast(0L)
                            end = totalSize - 1L
                        }
                        end = end.coerceAtMost(totalSize - 1L)
                        if (start <= end) isPartial = true
                    }
                }

                val contentLength = end - start + 1L
                val out = socket.getOutputStream()
                val header = StringBuilder()
                if (isPartial) {
                    header.append("HTTP/1.1 206 Partial Content\r\n")
                    header.append("Content-Range: bytes $start-$end/$totalSize\r\n")
                } else {
                    header.append("HTTP/1.1 200 OK\r\n")
                }
                header.append("Content-Type: $mime\r\n")
                header.append("Accept-Ranges: bytes\r\n")
                header.append("Content-Length: $contentLength\r\n")
                header.append("Access-Control-Allow-Origin: *\r\n")
                header.append("Connection: close\r\n\r\n")
                out.write(header.toString().toByteArray(Charsets.UTF_8))
                out.flush()

                if (method.equals("HEAD", ignoreCase = true)) return

                FileInputStream(fd.fileDescriptor).use { fis ->
                    fis.channel.position(start)
                    val buf = ByteArray(262144) // 256KB fast chunk buffer for multi-hour seeks
                    var remaining = contentLength
                    while (remaining > 0 && running) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = fis.read(buf, 0, toRead)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // Normal on seek abort
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun send404(socket: Socket) {
        try {
            val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(resp.toByteArray())
            socket.getOutputStream().flush()
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        executor.shutdownNow()
    }
}
