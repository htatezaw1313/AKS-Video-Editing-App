package com.aks.videoeditor

import android.content.Context
import android.net.Uri
import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class LocalMediaServer(
    private val context: Context,
    private val projectsRoot: File,
    private val fontsRoot: File
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    var port: Int = 0
        private set

    fun start() {
        if (running) return
        serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        port = serverSocket!!.localPort
        running = true
        Thread {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }.start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 20000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val fullTarget = parts[1]
            val pathOnly = fullTarget.substringBefore("?")
            val queryStr = fullTarget.substringAfter("?", "")

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            when {
                pathOnly == "/content" -> {
                    val uriParam = parseQueryParam(queryStr, "uri") ?: run {
                        sendSimple(socket, "400 Bad Request", "Missing uri")
                        return
                    }
                    serveContentUri(socket, Uri.parse(uriParam), rangeHeader)
                }
                pathOnly.startsWith("/fonts/") -> {
                    val fname = URLDecoder.decode(pathOnly.removePrefix("/fonts/"), "UTF-8")
                    if (fname.contains("..")) { sendSimple(socket, "403 Forbidden", "Forbidden"); return }
                    serveFile(socket, File(fontsRoot, fname), rangeHeader)
                }
                pathOnly.startsWith("/proj/") -> {
                    val rel = URLDecoder.decode(pathOnly.removePrefix("/proj/"), "UTF-8")
                    if (rel.contains("..")) { sendSimple(socket, "403 Forbidden", "Forbidden"); return }
                    serveFile(socket, File(projectsRoot, rel), rangeHeader)
                }
                else -> sendSimple(socket, "404 Not Found", "Not Found")
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveContentUri(socket: Socket, uri: Uri, rangeHeader: String?) {
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) { null }
        if (pfd == null) {
            sendSimple(socket, "404 Not Found", "Cannot open URI")
            return
        }
        pfd.use {
            val totalLen = it.statSize.coerceAtLeast(0L)
            val mime = context.contentResolver.getType(uri) ?: "video/mp4"
            val (start, end, isPartial) = parseRange(rangeHeader, totalLen)
            val contentLen = if (totalLen > 0) (end - start + 1).coerceAtLeast(0) else -1L

            val os = BufferedOutputStream(socket.getOutputStream(), 131072)
            val status = if (isPartial && totalLen > 0) "206 Partial Content" else "200 OK"
            val headers = StringBuilder().apply {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (contentLen >= 0) append("Content-Length: $contentLen\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                if (isPartial && totalLen > 0) {
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            os.write(headers.toString().toByteArray(Charsets.US_ASCII))

            FileInputStream(it.fileDescriptor).use { fis ->
                if (start > 0) {
                    fis.channel.position(start)
                }
                val buf = ByteArray(131072)
                var remaining = if (contentLen >= 0) contentLen else Long.MAX_VALUE
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val r = fis.read(buf, 0, toRead)
                    if (r <= 0) break
                    os.write(buf, 0, r)
                    if (contentLen >= 0) remaining -= r
                }
            }
            os.flush()
        }
    }

    private fun serveFile(socket: Socket, file: File, rangeHeader: String?) {
        if (!file.exists() || !file.isFile) {
            sendSimple(socket, "404 Not Found", "Not Found")
            return
        }
        val totalLen = file.length()
        val mime = when {
            file.name.endsWith(".mp4", true) -> "video/mp4"
            file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true) -> "image/jpeg"
            file.name.endsWith(".png", true) -> "image/png"
            file.name.endsWith(".ttf", true) -> "font/ttf"
            file.name.endsWith(".otf", true) -> "font/otf"
            else -> "application/octet-stream"
        }
        val (start, end, isPartial) = parseRange(rangeHeader, totalLen)
        val contentLen = (end - start + 1).coerceAtLeast(0)
        val os = BufferedOutputStream(socket.getOutputStream(), 131072)
        val status = if (isPartial) "206 Partial Content" else "200 OK"
        val headers = StringBuilder().apply {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $mime\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLen\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            if (isPartial) append("Content-Range: bytes $start-$end/$totalLen\r\n")
            append("Connection: close\r\n\r\n")
        }
        os.write(headers.toString().toByteArray(Charsets.US_ASCII))

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(131072)
            var remaining = contentLen
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val r = raf.read(buf, 0, toRead)
                if (r <= 0) break
                os.write(buf, 0, r)
                remaining -= r
            }
        }
        os.flush()
    }

    private fun parseRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean> {
        var start = 0L
        var end = (totalLen - 1).coerceAtLeast(0L)
        var isPartial = false
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(",")
            val bounds = spec.split("-")
            val s = bounds.getOrNull(0)?.trim()?.toLongOrNull()
            val e = bounds.getOrNull(1)?.trim()?.toLongOrNull()
            if (s != null) {
                start = s.coerceIn(0, (totalLen - 1).coerceAtLeast(0))
                end = (e ?: (totalLen - 1)).coerceIn(start, (totalLen - 1).coerceAtLeast(start))
                isPartial = true
            }
        }
        return Triple(start, end, isPartial)
    }

    private fun parseQueryParam(query: String, key: String): String? {
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) {
                return URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return null
    }

    private fun sendSimple(socket: Socket, status: String, body: String) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }
}
