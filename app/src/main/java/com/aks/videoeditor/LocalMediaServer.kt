package com.aks.videoeditor

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class LocalMediaServer(private val context: Context) {

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    var port: Int = 0
        private set

    private val idToUri = ConcurrentHashMap<String, Uri>()
    private val uriToId = ConcurrentHashMap<String, String>()
    private val idSeq = AtomicInteger(1)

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

    fun registerUri(uri: Uri): String {
        val key = uri.toString()
        uriToId[key]?.let { return it }
        val newId = idSeq.getAndIncrement().toString()
        idToUri[newId] = uri
        uriToId[key] = newId
        return newId
    }

    fun getUrlForId(id: String): String {
        return "http://127.0.0.1:$port/media/$id"
    }

    fun getFileName(uri: Uri): String {
        var name = "video_${System.currentTimeMillis() % 10000}.mp4"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) {
                    val v = c.getString(idx)
                    if (!v.isNullOrBlank()) name = v
                }
            }
        } catch (_: Exception) {}
        return name
    }

    fun getFileSize(uri: Uri): Long {
        var size = 0L
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst() && idx >= 0) {
                    size = c.getLong(idx)
                }
            }
        } catch (_: Exception) {}
        if (size <= 0L) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    size = pfd.statSize.coerceAtLeast(0L)
                }
            } catch (_: Exception) {}
        }
        return size
    }

    fun isUriReadable(uri: Uri): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 25000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val pathOnly = URLDecoder.decode(parts[1].substringBefore("?"), "UTF-8")

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            if (!pathOnly.startsWith("/media/")) {
                sendSimple(socket, "404 Not Found", "Not Found")
                return
            }
            val id = pathOnly.removePrefix("/media/")
            val uri = idToUri[id]
            if (uri == null) {
                sendSimple(socket, "404 Not Found", "Unknown media")
                return
            }

            serveContentUri(socket, uri, rangeHeader, method == "HEAD")
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveContentUri(socket: Socket, uri: Uri, rangeHeader: String?, headOnly: Boolean) {
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) { null }
        if (pfd == null) {
            sendSimple(socket, "404 Not Found", "Cannot open URI")
            return
        }
        pfd.use {
            var totalLen = it.statSize
            if (totalLen <= 0L) totalLen = getFileSize(uri)
            val mime = context.contentResolver.getType(uri) ?: "video/mp4"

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
            if (headOnly) {
                os.flush()
                return
            }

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

    private fun sendSimple(socket: Socket, status: String, body: String) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }
}
