package com.hx.phonesync.media

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class LocalAlbum(
    val name: String,
    val relPath: String,
    val photoCount: Int,
    val videoCount: Int,
    val totalBytes: Long,
    val latestModMs: Long
) {
    val totalCount: Int get() = photoCount + videoCount

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("rel_path", relPath)
        put("photo_count", photoCount)
        put("video_count", videoCount)
        put("total_bytes", totalBytes)
        put("latest_mod_ms", latestModMs)
    }
}

/**
 * Discovers real local photo/video albums on the phone via MediaStore (plus key WeChat/QQ download dirs)
 * so both Android and PC can present an authentic album-level backup checklist without losing folder layout.
 */
object MediaAlbumScanner {

    private const val CACHE_TTL_MS = 30_000L

    @Volatile
    private var cachedAlbums: List<LocalAlbum>? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    fun peekCached(): List<LocalAlbum>? = cachedAlbums

    private data class Acc(
        var bucketName: String,
        var photoCount: Int = 0,
        var videoCount: Int = 0,
        var totalBytes: Long = 0L,
        var latestModMs: Long = 0L
    )

    internal fun normalizeRelDir(raw: String): String {
        return raw.replace('\\', '/')
            .trim()
            .trimStart('/')
            .trimEnd('/')
    }

    internal fun friendlyAlbumName(relPath: String, rawBucket: String): String {
        val low = relPath.lowercase()
        return when {
            low == "dcim/camera" -> "相机"
            low == "pictures/screenshots" || low == "dcim/screenshots" -> "截屏"
            low == "dcim/screenrecorder" || low == "movies/screenrecorder" -> "录屏"
            low == "pictures/weixin" || low == "dcim/weixin" -> "微信图片"
            low == "download/weixin" -> "微信文件"
            low == "pictures/qq" || low == "tencent/qq_images" -> "QQ 图片"
            low == "download/qq" -> "QQ 文件"
            low == "pictures/weibo" || low == "sina/weibo/weibo" -> "微博"
            low == "pictures/redbook" || low == "dcim/redbook" -> "小红书"
            low == "dcim/creative" -> "相机创作"
            rawBucket.isNotBlank() -> rawBucket
            else -> relPath.substringAfterLast('/', relPath)
        }
    }

    internal fun albumPriority(relPath: String): Int {
        return when (relPath.lowercase()) {
            "dcim/camera" -> 0
            "pictures/screenshots", "dcim/screenshots" -> 1
            "dcim/screenrecorder", "movies/screenrecorder" -> 2
            "pictures/weixin", "dcim/weixin" -> 3
            "download/weixin" -> 4
            "pictures/qq", "tencent/qq_images" -> 5
            else -> 100
        }
    }

    internal fun isIgnoredRelPath(relPath: String): Boolean {
        val low = relPath.lowercase()
        if (low.isBlank()) return true
        if (low.startsWith("android/data") || low.startsWith("android/obb")) return true
        val segments = low.split('/')
        return segments.any { it.startsWith(".") || it == "thumbnails" || it == "cache" }
    }

    fun scan(context: Context, forceRefresh: Boolean = false): List<LocalAlbum> {
        val now = System.currentTimeMillis()
        val hit = cachedAlbums
        if (!forceRefresh && hit != null && (now - cachedAtMs) < CACHE_TTL_MS) {
            return hit
        }
        val map = linkedMapOf<String, Acc>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryMediaStore(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, map)
            queryMediaStore(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, map)
        }

        // Also surface common non-MediaStore user download dirs (e.g. WeChat saved docs) if non-empty.
        val root = Environment.getExternalStorageDirectory()
        for (extraRel in listOf("Download/WeiXin", "Download/QQ")) {
            val dir = File(root, extraRel)
            if (dir.exists() && dir.isDirectory && !map.containsKey(extraRel)) {
                var count = 0
                var bytes = 0L
                var latest = 0L
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && !f.name.startsWith(".")) {
                        count++
                        bytes += f.length()
                        if (f.lastModified() > latest) latest = f.lastModified()
                    }
                }
                if (count > 0) {
                    map[extraRel] = Acc(
                        bucketName = friendlyAlbumName(extraRel, dir.name),
                        photoCount = count,
                        totalBytes = bytes,
                        latestModMs = latest
                    )
                }
            }
        }

        return map.entries
            .map { (rel, acc) ->
                LocalAlbum(
                    name = friendlyAlbumName(rel, acc.bucketName),
                    relPath = rel,
                    photoCount = acc.photoCount,
                    videoCount = acc.videoCount,
                    totalBytes = acc.totalBytes,
                    latestModMs = acc.latestModMs
                )
            }
            .filter { it.totalCount > 0 }
            .sortedWith(
                compareBy<LocalAlbum>({ albumPriority(it.relPath) }, { -it.totalCount }, { it.relPath.lowercase() })
            )
            .also { result ->
                cachedAlbums = result
                cachedAtMs = System.currentTimeMillis()
            }
    }

    fun scanToJsonArray(context: Context, forceRefresh: Boolean = false): JSONArray {
        val arr = JSONArray()
        for (a in scan(context, forceRefresh)) {
            arr.put(a.toJson())
        }
        return arr
    }

    private fun queryMediaStore(
        context: Context,
        uri: android.net.Uri,
        isVideo: Boolean,
        out: MutableMap<String, Acc>
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val projection = arrayOf(
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.IS_PENDING
        )
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val isPending = cursor.getInt(4)
                    if (isPending != 0) continue
                    val rel = normalizeRelDir(cursor.getString(0).orEmpty())
                    if (isIgnoredRelPath(rel)) continue
                    val bucket = cursor.getString(1).orEmpty().trim()
                    val size = cursor.getLong(2).coerceAtLeast(0L)
                    val modMs = cursor.getLong(3) * 1000L
                    val acc = out.getOrPut(rel) { Acc(bucketName = bucket) }
                    if (acc.bucketName.isBlank() && bucket.isNotBlank()) {
                        acc.bucketName = bucket
                    }
                    if (isVideo) acc.videoCount++ else acc.photoCount++
                    acc.totalBytes += size
                    if (modMs > acc.latestModMs) acc.latestModMs = modMs
                }
            }
        }
    }
}
