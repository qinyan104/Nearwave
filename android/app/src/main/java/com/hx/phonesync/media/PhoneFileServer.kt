package com.hx.phonesync.media

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.hx.phonesync.protocol.ProtocolConstants
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.security.LocalIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Embedded mTLS 1.3 file server on port 48191.
 *
 * - /api/v1/files/ : MediaStore hot-photo API (kept for Z:\最近拍摄\)
 * - /api/v1/fs/    : Full /sdcard/ directory tree API (for Z:\手机存储\) with 256KB buffered Range streaming
 */
class PhoneFileServer(
    private val context: Context,
    private val identityManager: DeviceIdentityManager,
    private val localIdentity: LocalIdentity
) {
    // SynchronousQueue ensures every accepted socket gets a worker immediately (up to 64)
    // instead of starving behind keep-alive sockets in a bounded LinkedBlockingQueue!
    private val executor = ThreadPoolExecutor(
        8,
        64,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadPoolExecutor.AbortPolicy()
    )
    private val lifecycleLock = Any()
    private val activeSockets = CopyOnWriteArraySet<SSLSocket>()
    private val partInitLocks = ConcurrentHashMap<String, Any>()
    @Volatile
    private var running = false
    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    private val storageRoot: File by lazy { Environment.getExternalStorageDirectory().canonicalFile }
    private val bufSize = 512 * 1024

    fun isRunning(): Boolean = running

    fun start(restart: Boolean = false) {
        synchronized(lifecycleLock) {
            if (running) {
                if (!restart) return
                stopLocked()
            }
            val pcCert = identityManager.loadTrustedPcCert() ?: return
            runCatching {
                val (ctx, _) = identityManager.buildPinnedSSLContext(localIdentity, pcCert)
                val ss = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(ProtocolConstants.FILE_PORT))
                ss.needClientAuth = true
                serverSocket = ss
                running = true

                acceptThread = Thread({
                    while (running && serverSocket === ss) {
                        val sock = runCatching { ss.accept() as SSLSocket }.getOrNull() ?: break
                        activeSockets.add(sock)
                        try {
                            executor.execute {
                                try {
                                    handleSocket(sock)
                                } finally {
                                    activeSockets.remove(sock)
                                }
                            }
                        } catch (_: Exception) {
                            activeSockets.remove(sock)
                            runCatching { sock.close() }
                        }
                    }
                }, "PhoneFileServer-Accept").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopLocked()
        }
    }

    fun shutdown() {
        stop()
        runCatching { executor.shutdownNow() }
    }

    private fun stopLocked() {
        running = false
        val ss = serverSocket
        serverSocket = null
        runCatching { ss?.close() }
        for (sock in activeSockets) {
            runCatching { sock.close() }
        }
        activeSockets.clear()
    }

    private fun handleSocket(sock: SSLSocket) {
        // Clients (Explorer / rclone / video players) routinely abort Range reads on seek/preview;
        // never let a normal client disconnect crash the whole app process.
        runCatching {
            runCatching { sock.tcpNoDelay = true }
            runCatching { sock.sendBufferSize = 2 * 1024 * 1024 }
            runCatching { sock.receiveBufferSize = 2 * 1024 * 1024 }
            sock.use {
                val ins = BufferedInputStream(it.inputStream, bufSize)
                val out = BufferedOutputStream(it.outputStream, bufSize)

                while (running) {
                    // Short idle keep-alive timeout so abandoned sockets release threads promptly.
                    it.soTimeout = 15_000
                    val requestLine = readAsciiLine(ins) ?: break
                    val parts = requestLine.split(" ")
                    if (parts.size < 2) break
                    val method = parts[0].uppercase()
                    val target = parts[1]

                    var rangeHeader: String? = null
                    var contentLength = 0L
                    var connectionHeader = ""
                    while (true) {
                        val line = readAsciiLine(ins) ?: return
                        if (line.isEmpty()) break
                        when {
                            line.startsWith("Range:", ignoreCase = true) ->
                                rangeHeader = line.substringAfter(":").trim()
                            line.startsWith("Content-Length:", ignoreCase = true) ->
                                contentLength = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                            line.startsWith("Connection:", ignoreCase = true) ->
                                connectionHeader = line.substringAfter(":").trim().lowercase()
                        }
                    }

                    // Generous active transfer timeout once a request is being processed.
                    it.soTimeout = 60_000

                    val keepAlive = connectionHeader != "close"
                    val pathOnly = target.substringBefore("?")
                    val query = target.substringAfter("?", "")
                    val relPath = getQueryParam(query, "path")

                    when {
                        // Full storage API (Z:\手机存储\)
                        pathOnly == "/api/v1/control/pc-hello" && method == "POST" -> handlePcHello(out, getQueryParam(query, "ip"), keepAlive)
                        pathOnly == "/api/v1/fs/list" -> handleFsList(out, relPath, keepAlive)
                        pathOnly == "/api/v1/fs/walk" -> handleFsWalk(out, relPath, keepAlive)
                        pathOnly == "/api/v1/media/albums" -> handleMediaAlbums(out, getQueryParam(query, "refresh") == "1", keepAlive)
                        pathOnly == "/api/v1/fs/stat" -> handleFsStat(out, relPath, keepAlive)
                        pathOnly == "/api/v1/fs/file" && method == "GET" -> handleFsGet(out, relPath, rangeHeader, keepAlive)
                        pathOnly == "/api/v1/fs/file" && method == "PUT" -> handleFsPut(ins, out, relPath, contentLength, keepAlive)
                        pathOnly == "/api/v1/fs/chunk" && method == "PUT" -> handleFsChunkPut(ins, out, relPath, getQueryParam(query, "offset").toLongOrNull() ?: -1L, contentLength, keepAlive)
                        pathOnly == "/api/v1/fs/commit" && method == "POST" -> handleFsCommit(out, relPath, getQueryParam(query, "size").toLongOrNull() ?: -1L, keepAlive)
                        pathOnly == "/api/v1/fs/part" && method == "DELETE" -> handleFsAbortPart(out, relPath, keepAlive)
                        pathOnly == "/api/v1/fs/file" && method == "DELETE" -> handleFsDelete(out, relPath, keepAlive)
                        pathOnly == "/api/v1/fs/mkdir" && method == "POST" -> handleFsMkdir(out, relPath, keepAlive)

                        // Legacy hot-photo API (Z:\最近拍摄\)
                        pathOnly == "/api/v1/files/list" -> handleLegacyList(out, keepAlive)
                        pathOnly == "/api/v1/files/blob" -> handleLegacyBlob(out, relPath, rangeHeader, keepAlive)
                        else -> sendText(out, "404 Not Found", "not found", keepAlive)
                    }

                    if (!keepAlive) break
                }
            }
        }
    }

    private fun resolveSafeFile(relPath: String): File? {
        val cleaned = relPath.replace('\\', '/').trimStart('/')
        val target = File(storageRoot, cleaned).canonicalFile
        val rootPath = storageRoot.path
        if (target.path != rootPath && !target.path.startsWith(rootPath + File.separator)) {
            return null // block path traversal
        }
        return target
    }

    private fun handlePcHello(out: OutputStream, pcIp: String, keepAlive: Boolean) {
        val ip = pcIp.trim()
        if (ip.isEmpty()) {
            sendText(out, "400 Bad Request", "missing ip", keepAlive)
            return
        }
        val prefs = context.getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (prefs.getBoolean(com.hx.phonesync.sync.ConnectionStateStore.PREF_MANUAL_DISCONNECT, false) ||
            com.hx.phonesync.sync.ConnectionStateStore.current.isManualPaused
        ) {
            sendJson(out, """{"ok":true,"paused":true}""", keepAlive)
            return
        }
        val oldIp = prefs.getString("pc_ip", "").orEmpty()
        if (ip != oldIp) {
            prefs.edit().putString("pc_ip", ip).apply()
        }
        if (!com.hx.phonesync.sync.ConnectionStateStore.current.isOnline || ip != oldIp) {
            val svc = android.content.Intent(context, com.hx.phonesync.PhoneSyncService::class.java).apply {
                action = com.hx.phonesync.PhoneSyncService.ACTION_START
                putExtra(com.hx.phonesync.PhoneSyncService.EXTRA_PC_IP, ip)
                putExtra(com.hx.phonesync.PhoneSyncService.EXTRA_TRIGGER, "pc")
            }
            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, svc) }
        }
        sendJson(out, """{"ok":true,"pc_ip":"$ip"}""", keepAlive)
    }

    private fun handleFsList(out: OutputStream, relPath: String, keepAlive: Boolean) {
        val dir = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (!dir.exists() || !dir.isDirectory) {
            return sendText(out, "404 Not Found", "dir not found", keepAlive)
        }
        val arr = JSONArray()
        val children = dir.listFiles() ?: emptyArray()
        children
            .filterNot { it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            .forEach { f ->
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("is_dir", f.isDirectory)
                    put("size", if (f.isDirectory) 0L else f.length())
                    put("mod_ms", f.lastModified())
                })
            }
        sendJson(out, arr.toString(), keepAlive)
    }

    private fun handleMediaAlbums(out: OutputStream, forceRefresh: Boolean, keepAlive: Boolean) {
        val arr = MediaAlbumScanner.scanToJsonArray(context, forceRefresh)
        sendJson(out, arr.toString(), keepAlive)
    }

    /**
     * Recursively lists all regular non-hidden files under [relPath] in one round-trip
     * for fast incremental backup diffing (Way B: exact /sdcard/ relative paths preserved).
     */
    private fun handleFsWalk(out: OutputStream, relPath: String, keepAlive: Boolean) {
        val cleaned = relPath.replace('\\', '/').trim().trimStart('/').trimEnd('/')
        if (cleaned.isEmpty()) {
            return sendText(out, "400 Bad Request", "path required", keepAlive)
        }
        val baseDir = resolveSafeFile(cleaned) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (!baseDir.exists() || !baseDir.isDirectory) {
            return sendJson(out, "[]", keepAlive)
        }

        val rootPath = storageRoot.path
        val arr = JSONArray()
        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(baseDir to 0)
        var count = 0
        val maxEntries = 100_000

        while (stack.isNotEmpty() && count < maxEntries) {
            val (dir, depth) = stack.removeLast()
            if (depth > 16) continue
            val children = dir.listFiles() ?: continue
            for (f in children) {
                val name = f.name
                val nameLow = name.lowercase()
                if (name.startsWith(".") || name.startsWith(".pending-") || name.startsWith(".trashed-")) continue
                if (f.isFile && (nameLow.endsWith(".tmp") || nameLow.endsWith(".part") || nameLow.endsWith(".crdownload"))) continue
                if (f.isDirectory) {
                    if (!name.equals("thumbnails", ignoreCase = true)) {
                        stack.addLast(f to (depth + 1))
                    }
                } else if (f.isFile) {
                    val full = f.path
                    val rel = if (full.startsWith(rootPath + File.separator)) {
                        full.substring(rootPath.length + 1).replace('\\', '/')
                    } else {
                        continue
                    }
                    arr.put(JSONObject().apply {
                        put("rel_path", rel)
                        put("size", f.length())
                        put("mod_ms", f.lastModified())
                    })
                    count++
                    if (count >= maxEntries) break
                }
            }
        }
        sendJson(out, arr.toString(), keepAlive)
    }

    private fun handleFsStat(out: OutputStream, relPath: String, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (!f.exists()) {
            return sendText(out, "404 Not Found", "not found", keepAlive)
        }
        val obj = JSONObject().apply {
            put("name", if (f.path == storageRoot.path) "手机存储" else f.name)
            put("is_dir", f.isDirectory)
            put("size", if (f.isDirectory) 0L else f.length())
            put("mod_ms", f.lastModified())
        }
        sendJson(out, obj.toString(), keepAlive)
    }

    private fun handleFsGet(out: OutputStream, relPath: String, rangeHeader: String?, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (!f.exists() || !f.isFile) {
            return sendText(out, "404 Not Found", "file not found", keepAlive)
        }
        val fileSize = f.length()
        var start = 0L
        var end = (fileSize - 1).coerceAtLeast(0L)
        var isPartial = false
        if (fileSize > 0 && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").split("-")
            start = spec.getOrNull(0)?.toLongOrNull() ?: 0L
            end = spec.getOrNull(1)?.toLongOrNull() ?: (fileSize - 1)
            if (start < 0) start = 0
            if (end >= fileSize) end = fileSize - 1
            if (start > end) return sendText(out, "416 Range Not Satisfiable", "bad range", keepAlive)
            isPartial = true
        }
        val length = if (fileSize == 0L) 0L else (end - start + 1)

        val status = if (isPartial) "206 Partial Content" else "200 OK"
        val connValue = if (keepAlive) "keep-alive" else "close"
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (isPartial) append("Content-Range: bytes $start-$end/$fileSize\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: $connValue\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))

        if (length > 0) {
            val buf = ByteArray(bufSize)
            if (isPartial && start > 0) {
                RandomAccessFile(f, "r").use { raf ->
                    raf.seek(start)
                    var rem = length
                    while (rem > 0) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        rem -= n
                    }
                }
            } else {
                FileInputStream(f).use { fis ->
                    var rem = length
                    while (rem > 0) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        rem -= n
                    }
                }
            }
        }
        out.flush()
    }

    private fun partFileFor(target: File): File =
        File(target.parentFile ?: storageRoot, ".nearwave.part.${target.name}")

    private fun triggerMediaScan(file: File) {
        if (file.length() <= 0L) return
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        }
    }

    private fun handleFsPut(ins: BufferedInputStream, out: OutputStream, relPath: String, contentLength: Long, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (contentLength < 0L) {
            return sendText(out, "400 Bad Request", "invalid content-length", keepAlive)
        }
        val part = partFileFor(f)
        try {
            f.parentFile?.mkdirs()
            val buf = ByteArray(bufSize)
            var received = 0L
            FileOutputStream(part).use { fos ->
                var rem = contentLength
                while (rem > 0) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    rem -= n
                    received += n
                }
            }
            if (received != contentLength) {
                part.delete()
                return sendText(out, "400 Bad Request", "incomplete upload", false)
            }
            if (!part.renameTo(f)) {
                f.delete()
                if (!part.renameTo(f)) {
                    part.delete()
                    return sendText(out, "500 Internal Server Error", "commit rename failed", keepAlive)
                }
            }
            triggerMediaScan(f)
            sendJson(out, """{"ok":true,"size":${f.length()}}""", keepAlive)
        } catch (e: Exception) {
            runCatching { part.delete() }
            sendText(out, "500 Internal Server Error", e.message ?: "write failed", false)
        }
    }

    private fun handleFsChunkPut(
        ins: BufferedInputStream,
        out: OutputStream,
        relPath: String,
        offset: Long,
        contentLength: Long,
        keepAlive: Boolean
    ) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (offset < 0L || contentLength < 0L) {
            return sendText(out, "400 Bad Request", "invalid offset or length", keepAlive)
        }
        val part = partFileFor(f)
        try {
            val initLock = partInitLocks.computeIfAbsent(part.path) { Any() }
            synchronized(initLock) {
                f.parentFile?.mkdirs()
                if (!part.exists()) {
                    part.createNewFile()
                }
            }

            val buf = ByteArray(bufSize)
            var pos = offset
            var received = 0L
            RandomAccessFile(part, "rw").use { raf ->
                val ch = raf.channel
                var rem = contentLength
                while (rem > 0) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    val bb = ByteBuffer.wrap(buf, 0, n)
                    while (bb.hasRemaining()) {
                        val written = ch.write(bb, pos)
                        pos += written
                    }
                    rem -= n
                    received += n
                }
            }
            if (received != contentLength) {
                return sendText(out, "400 Bad Request", "incomplete chunk", false)
            }
            sendJson(out, """{"ok":true,"offset":$offset,"size":$received}""", keepAlive)
        } catch (e: Exception) {
            sendText(out, "500 Internal Server Error", e.message ?: "chunk write failed", false)
        }
    }

    private fun handleFsCommit(out: OutputStream, relPath: String, expectedSize: Long, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        val part = partFileFor(f)
        val initLock = partInitLocks.computeIfAbsent(part.path) { Any() }
        try {
            synchronized(initLock) {
                if (!part.exists()) {
                    return sendText(out, "404 Not Found", "part file missing", keepAlive)
                }
                if (expectedSize >= 0L) {
                    RandomAccessFile(part, "rw").use { raf ->
                        raf.setLength(expectedSize)
                    }
                }
                if (!part.renameTo(f)) {
                    f.delete()
                    if (!part.renameTo(f)) {
                        return sendText(out, "500 Internal Server Error", "commit rename failed", keepAlive)
                    }
                }
            }
            partInitLocks.remove(part.path)
            triggerMediaScan(f)
            sendJson(out, """{"ok":true,"size":${f.length()}}""", keepAlive)
        } catch (e: Exception) {
            partInitLocks.remove(part.path)
            sendText(out, "500 Internal Server Error", e.message ?: "commit failed", keepAlive)
        }
    }

    private fun handleFsAbortPart(out: OutputStream, relPath: String, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        val part = partFileFor(f)
        partInitLocks.remove(part.path)
        runCatching { part.delete() }
        sendJson(out, """{"ok":true}""", keepAlive)
    }

    private fun handleFsMkdir(out: OutputStream, relPath: String, keepAlive: Boolean) {
        val f = resolveSafeFile(relPath) ?: return sendText(out, "403 Forbidden", "invalid path", keepAlive)
        if (f.exists() && f.isDirectory) {
            sendJson(out, """{"ok":true}""", keepAlive)
            return
        }
        if (f.mkdirs()) {
            sendJson(out, """{"ok":true}""", keepAlive)
        } else {
            sendText(out, "500 Internal Server Error", "mkdir failed", keepAlive)
        }
    }

    private fun handleFsDelete(out: OutputStream, relPath: String, keepAlive: Boolean) {
        // Remote delete is intentionally disabled (least-privilege safety policy).
        sendText(out, "403 Forbidden", "remote delete is disabled by policy", keepAlive)
    }

    private fun handleLegacyList(out: OutputStream, keepAlive: Boolean) {
        val arr = JSONArray()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN
        )
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_TAKEN} DESC"
        )?.use { c ->
            var count = 0
            while (c.moveToNext() && count < 200) {
                val name = c.getString(1) ?: continue
                val relDir = c.getString(2) ?: "DCIM/"
                arr.put(JSONObject().apply {
                    put("media_id", c.getLong(0).toString())
                    put("file_name", name)
                    put("rel_path", "$relDir$name")
                    put("size_bytes", c.getLong(3))
                    put("taken_at_ms", c.getLong(4))
                })
                count++
            }
        }
        sendJson(out, arr.toString(), keepAlive)
    }

    private fun handleLegacyBlob(out: OutputStream, relPath: String, rangeHeader: String?, keepAlive: Boolean) {
        val fileName = relPath.substringAfterLast('/')
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.SIZE)
        var foundUri: Uri? = null
        var fileSize = 0L

        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf(fileName),
            "${MediaStore.Images.Media._ID} DESC"
        )?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                fileSize = c.getLong(1)
                foundUri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
            }
        }

        val uri = foundUri ?: return sendText(out, "404 Not Found", "file not found", keepAlive)
        var start = 0L
        var end = fileSize - 1
        var isPartial = false
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").split("-")
            start = spec.getOrNull(0)?.toLongOrNull() ?: 0L
            end = spec.getOrNull(1)?.toLongOrNull() ?: (fileSize - 1)
            if (end >= fileSize) end = fileSize - 1
            isPartial = true
        }
        val length = (end - start + 1).coerceAtLeast(0L)

        context.contentResolver.openInputStream(uri)?.use { ins ->
            if (start > 0) ins.skip(start)
            val status = if (isPartial) "206 Partial Content" else "200 OK"
            val connValue = if (keepAlive) "keep-alive" else "close"
            val headers = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (isPartial) append("Content-Range: bytes $start-$end/$fileSize\r\n")
                append("Content-Length: $length\r\n")
                append("Connection: $connValue\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.UTF_8))

            val buf = ByteArray(bufSize)
            var remaining = length
            while (remaining > 0) {
                val n = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        } ?: sendText(out, "500 Internal Server Error", "cannot open stream", keepAlive)
    }

    private fun readAsciiLine(ins: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun getQueryParam(query: String, key: String): String {
        if (query.isEmpty()) return ""
        for (pair in query.split("&")) {
            val k = pair.substringBefore("=")
            if (k == key) {
                return URLDecoder.decode(pair.substringAfter("=", ""), "UTF-8")
            }
        }
        return ""
    }

    private fun sendJson(out: OutputStream, json: String, keepAlive: Boolean) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val connValue = if (keepAlive) "keep-alive" else "close"
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: $connValue\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sendText(out: OutputStream, status: String, text: String, keepAlive: Boolean) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val connValue = if (keepAlive) "keep-alive" else "close"
        val hdr = "HTTP/1.1 $status\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: $connValue\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
