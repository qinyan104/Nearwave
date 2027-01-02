package com.hx.phonesync.sync

import com.hx.phonesync.protocol.ProtocolConstants
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.security.LocalIdentity
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class RemoteClipboardEntry(
    val id: Long,
    val isPhone: Boolean,
    val mime: String,
    val text: String,
    val sizeBytes: Long,
    val pinned: Boolean,
    val updatedAt: Long
)

data class PcDrive(
    val name: String,
    val path: String
)

data class PcFsEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modTime: Long
)

data class PcBackupConfig(
    val targetDir: String,
    val selectedPaths: List<String>,
    val autoOnConnect: Boolean
)

data class PcBackupStatus(
    val state: String,
    val currentFile: String,
    val totalFiles: Int,
    val copiedFiles: Int,
    val skippedFiles: Int,
    val failedFiles: Int,
    val totalBytes: Long,
    val copiedBytes: Long,
    val speedBps: Long,
    val lastBackupAt: Long,
    val lastSummary: String,
    val error: String
) {
    val isRunning: Boolean get() = state == "scanning" || state == "running"
}

/**
 * mTLS 1.3 HTTPS client for querying PC clipboard history and reading/writing PC disks.
 * Only works with an already-paired PC certificate pinned via DeviceIdentityManager.
 */
class PcRemoteClient(
    private val identityManager: DeviceIdentityManager,
    private val localIdentity: LocalIdentity
) {
    @Volatile
    private var cachedClient: OkHttpClient? = null

    private fun client(): OkHttpClient {
        cachedClient?.let { return it }
        val pcCert = identityManager.loadTrustedPcCert()
            ?: throw IllegalStateException("尚未配对电脑")
        val (ctx, tm) = identityManager.buildPinnedSSLContext(localIdentity, pcCert)
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build().also { cachedClient = it }
    }

    fun resetClient() {
        cachedClient = null
    }

    private fun baseUrl(pcIp: String) = "https://${pcIp.trim()}:${ProtocolConstants.CONTROL_PORT}"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun fetchDeviceName(pcIp: String): Result<String> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/ping"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val o = JSONObject(resp.body?.string().orEmpty())
                o.optString("device_name").trim()
            }
        }
    }

    fun fetchWallpaper(pcIp: String): Result<ByteArray> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/wallpaper"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                resp.body?.bytes() ?: error("empty wallpaper")
            }
        }
    }

    fun uploadWallpaper(pcIp: String, bytes: ByteArray): Result<Boolean> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/wallpaper"
            val req = Request.Builder()
                .url(url)
                .post(bytes.toRequestBody("image/jpeg".toMediaType()))
                .build()
            client().newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }
    }

    fun fetchClipboard(pcIp: String, query: String = "", source: String = "all", limit: Int = 80): Result<List<RemoteClipboardEntry>> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/clipboard?q=${enc(query)}&source=${enc(source)}&limit=$limit"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                val arr = JSONArray(body)
                val out = ArrayList<RemoteClipboardEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        RemoteClipboardEntry(
                            id = o.optLong("id"),
                            isPhone = o.optBoolean("isPhone"),
                            mime = o.optString("mime", "text/plain"),
                            text = o.optString("text"),
                            sizeBytes = o.optLong("sizeBytes"),
                            pinned = o.optBoolean("pinned"),
                            updatedAt = o.optLong("updatedAt")
                        )
                    )
                }
                out
            }
        }
    }

    fun fetchClipboardMediaBytes(pcIp: String, id: Long): Result<ByteArray> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/clipboard/media?id=$id"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                resp.body?.bytes() ?: ByteArray(0)
            }
        }
    }

    fun downloadClipboardMediaToFile(pcIp: String, id: Long, destFile: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): Result<Long> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/clipboard/media?id=$id"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                destFile.parentFile?.mkdirs()
                val totalLen = resp.body?.contentLength() ?: -1L
                val input = resp.body?.byteStream() ?: error("empty body")
                var done = 0L
                destFile.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, totalLen)
                    }
                }
                done
            }
        }
    }

    fun pinClipboard(pcIp: String, id: Long): Result<Boolean> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/clipboard/pin?id=$id"
            val req = Request.Builder().url(url).post("".toRequestBody(null)).build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                JSONObject(resp.body?.string().orEmpty()).optBoolean("pinned", false)
            }
        }
    }

    fun deleteClipboard(pcIp: String, id: Long): Result<Unit> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/clipboard/delete?id=$id"
            val req = Request.Builder().url(url).post("".toRequestBody(null)).build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
            }
        }
    }

    fun listDrives(pcIp: String): Result<List<PcDrive>> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/fs/drives"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val arr = JSONArray(resp.body?.string().orEmpty())
                val out = ArrayList<PcDrive>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(PcDrive(o.optString("name"), o.optString("path")))
                }
                out
            }
        }
    }

    fun listDir(pcIp: String, path: String): Result<List<PcFsEntry>> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/fs/list?path=${enc(path)}"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
                val arr = JSONArray(resp.body?.string().orEmpty())
                val out = ArrayList<PcFsEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        PcFsEntry(
                            name = o.optString("name"),
                            path = o.optString("path"),
                            isDir = o.optBoolean("isDir"),
                            size = o.optLong("size"),
                            modTime = o.optLong("modTime")
                        )
                    )
                }
                out
            }
        }
    }

    fun downloadFile(
        pcIp: String,
        remotePath: String,
        destFile: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Result<Long> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/fs/file?path=${enc(remotePath)}"
            destFile.parentFile?.mkdirs()
            val partFile = File(destFile.parentFile, "${destFile.name}.part")
            var resumeOffset = if (partFile.exists()) partFile.length() else 0L

            fun executeDownload(offset: Long): Long {
                val reqBuilder = Request.Builder().url(url).get()
                if (offset > 0L) {
                    reqBuilder.header("Range", "bytes=$offset-")
                }
                client().newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && offset > 0L) {
                        // Stale partial file larger than remote; restart cleanly from 0.
                        partFile.delete()
                        return executeDownload(0L)
                    }
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")

                    val append = resp.code == 206 && offset > 0L
                    val bodyLen = resp.body?.contentLength() ?: -1L
                    val totalLen = when {
                        append && bodyLen >= 0L -> offset + bodyLen
                        bodyLen >= 0L -> bodyLen
                        else -> -1L
                    }
                    val input = resp.body?.byteStream() ?: error("empty body")
                    var total = if (append) offset else 0L
                    var lastEmit = 0L
                    java.io.FileOutputStream(partFile, append).use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                lastEmit = now
                                onProgress(total, totalLen)
                            }
                        }
                    }
                    onProgress(total, totalLen)
                    if (destFile.exists()) destFile.delete()
                    if (!partFile.renameTo(destFile)) {
                        partFile.copyTo(destFile, overwrite = true)
                        partFile.delete()
                    }
                    return total
                }
            }

            executeDownload(resumeOffset)
        }
    }

    private fun getUploadOffset(pcIp: String, remotePath: String): Long {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/fs/upload-status?path=${enc(remotePath)}"
            val req = Request.Builder().url(url).get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use 0L
                JSONObject(resp.body?.string().orEmpty()).optLong("receivedBytes", 0L).coerceAtLeast(0L)
            }
        }.getOrDefault(0L)
    }

    fun uploadFile(
        pcIp: String,
        remotePath: String,
        localFile: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Result<Long> {
        return runCatching {
            val totalLen = localFile.length()
            val initialOffset = getUploadOffset(pcIp, remotePath).let { if (it in 1 until totalLen) it else 0L }

            fun executeUpload(offset: Long, retried: Boolean): Long {
                val url = "${baseUrl(pcIp)}/api/v1/fs/file?path=${enc(remotePath)}&offset=$offset&total=$totalLen"
                val remain = (totalLen - offset).coerceAtLeast(0L)
                val body = streamingBody(
                    contentLength = remain,
                    openStream = {
                        val ins = localFile.inputStream()
                        if (offset > 0L) {
                            var skipped = 0L
                            while (skipped < offset) {
                                val n = ins.skip(offset - skipped)
                                if (n <= 0) break
                                skipped += n
                            }
                        }
                        ins
                    },
                    onProgress = { done, _ -> onProgress(offset + done, totalLen) }
                )
                val req = Request.Builder().url(url).put(body).build()
                client().newCall(req).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (resp.code == 409 && !retried) {
                        val serverOffset = runCatching {
                            JSONObject(respText).optLong("receivedBytes", 0L)
                        }.getOrDefault(0L).let { if (it in 0 until totalLen) it else 0L }
                        return executeUpload(serverOffset, retried = true)
                    }
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: $respText")
                    onProgress(totalLen, totalLen)
                    return totalLen
                }
            }

            executeUpload(initialOffset, retried = false)
        }
    }

    /**
     * Streams any InputStream directly over mTLS 1.3 to PC's quick-drop folder
     * without copying large files into cacheDir first.
     */
    fun quickDropStream(
        pcIp: String,
        fileName: String,
        contentLength: Long,
        openStream: () -> InputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Result<Long> {
        return runCatching {
            val url = "${baseUrl(pcIp)}/api/v1/drop?name=${enc(fileName)}"
            var transferred = 0L
            val body = streamingBody(contentLength, openStream) { done, total ->
                transferred = done
                onProgress(done, total)
            }
            val req = Request.Builder().url(url).put(body).build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
                transferred
            }
        }
    }

    private fun streamingBody(
        contentLength: Long,
        openStream: () -> InputStream,
        onProgress: (Long, Long) -> Unit
    ): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType = "application/octet-stream".toMediaType()
        override fun contentLength(): Long = if (contentLength >= 0L) contentLength else -1L
        override fun writeTo(sink: BufferedSink) {
            openStream().use { ins ->
                val buf = ByteArray(128 * 1024)
                var done = 0L
                var lastEmit = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    sink.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 120L) {
                        lastEmit = now
                        onProgress(done, contentLength)
                    }
                }
                onProgress(done, contentLength)
            }
        }
    }

    fun mkdir(pcIp: String, remotePath: String): Result<Unit> {
        return runCatching {
            val json = JSONObject().put("path", remotePath).toString()
            val req = Request.Builder()
                .url("${baseUrl(pcIp)}/api/v1/fs/mkdir")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
            }
        }
    }

    fun fetchBackupConfig(pcIp: String): Result<PcBackupConfig> {
        return runCatching {
            val req = Request.Builder().url("${baseUrl(pcIp)}/api/v1/backup/config").get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                parseBackupConfig(JSONObject(resp.body?.string().orEmpty()))
            }
        }
    }

    fun updateBackupConfig(
        pcIp: String,
        selectedPaths: List<String>? = null,
        autoOnConnect: Boolean? = null
    ): Result<PcBackupConfig> {
        return runCatching {
            val bodyObj = JSONObject()
            if (selectedPaths != null) {
                val arr = JSONArray()
                selectedPaths.forEach { arr.put(it) }
                bodyObj.put("selectedPaths", arr)
            }
            if (autoOnConnect != null) {
                bodyObj.put("autoOnConnect", autoOnConnect)
            }
            val req = Request.Builder()
                .url("${baseUrl(pcIp)}/api/v1/backup/config")
                .post(bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                parseBackupConfig(JSONObject(resp.body?.string().orEmpty()))
            }
        }
    }

    fun fetchBackupStatus(pcIp: String): Result<PcBackupStatus> {
        return runCatching {
            val req = Request.Builder().url("${baseUrl(pcIp)}/api/v1/backup/status").get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                parseBackupStatus(JSONObject(resp.body?.string().orEmpty()))
            }
        }
    }

    fun startBackup(pcIp: String): Result<Unit> {
        return runCatching {
            val req = Request.Builder()
                .url("${baseUrl(pcIp)}/api/v1/backup/start")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errMsg = runCatching { JSONObject(resp.body?.string().orEmpty()).optString("error") }.getOrDefault("")
                    error(errMsg.ifBlank { "HTTP ${resp.code}" })
                }
            }
        }
    }

    fun cancelBackup(pcIp: String): Result<Unit> {
        return runCatching {
            val req = Request.Builder()
                .url("${baseUrl(pcIp)}/api/v1/backup/cancel")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
            }
        }
    }

    private fun parseBackupConfig(o: JSONObject): PcBackupConfig {
        val list = mutableListOf<String>()
        val arr = o.optJSONArray("selectedPaths")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) list.add(s)
            }
        }
        return PcBackupConfig(
            targetDir = o.optString("targetDir"),
            selectedPaths = list,
            autoOnConnect = o.optBoolean("autoOnConnect", false)
        )
    }

    private fun parseBackupStatus(o: JSONObject): PcBackupStatus = PcBackupStatus(
        state = o.optString("state", "idle"),
        currentFile = o.optString("currentFile", ""),
        totalFiles = o.optInt("totalFiles", 0),
        copiedFiles = o.optInt("copiedFiles", 0),
        skippedFiles = o.optInt("skippedFiles", 0),
        failedFiles = o.optInt("failedFiles", 0),
        totalBytes = o.optLong("totalBytes", 0L),
        copiedBytes = o.optLong("copiedBytes", 0L),
        speedBps = o.optLong("speedBps", 0L),
        lastBackupAt = o.optLong("lastBackupAt", 0L),
        lastSummary = o.optString("lastSummary", ""),
        error = o.optString("error", "")
    )
}
