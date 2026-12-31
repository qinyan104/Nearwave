package com.hx.phonesync.media

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.util.concurrent.atomic.AtomicLong

data class HotPhotoEvent(
    val mediaId: String,
    val fileName: String,
    val relPath: String,
    val sizeBytes: Long,
    val takenAtMs: Long
)

/**
 * Watches MediaStore for newly taken photos and emits hot-push events to the PC sync channel.
 */
class HotPhotoObserver(
    private val context: Context,
    private val onNewPhoto: (HotPhotoEvent) -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())) {

    private val lastSeenId = AtomicLong(-1L)

    fun register() {
        lastSeenId.set(queryLatestMediaId())
        context.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            this
        )
    }

    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        val latest = queryLatestPhoto() ?: return
        val prev = lastSeenId.get()
        val idNum = latest.mediaId.toLongOrNull() ?: return
        if (idNum > prev && lastSeenId.compareAndSet(prev, idNum)) {
            onNewPhoto(latest)
        }
    }

    private fun queryLatestMediaId(): Long {
        return queryLatestPhoto()?.mediaId?.toLongOrNull() ?: -1L
    }

    private fun queryLatestPhoto(): HotPhotoEvent? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN
        )
        val sort = "${MediaStore.Images.Media._ID} DESC"
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sort
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val id = cursor.getLong(0).toString()
            val name = cursor.getString(1) ?: return null
            val relDir = cursor.getString(2) ?: "DCIM/"
            val size = cursor.getLong(3)
            val takenAt = cursor.getLong(4)
            return HotPhotoEvent(
                mediaId = id,
                fileName = name,
                relPath = "$relDir$name",
                sizeBytes = size,
                takenAtMs = takenAt
            )
        }
        return null
    }
}
