package com.hx.phonesync.sync

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Lightweight in-process event bus triggered when the PC broadcasts a "backup_updated" WS hint
 * so BackupScreen stays instantaneously synchronized with PC album selections and auto-backup toggles.
 */
object BackupSyncEvents {
    private val _events = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    val events: SharedFlow<Long> = _events.asSharedFlow()

    fun notifyChanged() {
        _events.tryEmit(System.currentTimeMillis())
    }
}
