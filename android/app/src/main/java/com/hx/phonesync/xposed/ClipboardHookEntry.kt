package com.hx.phonesync.xposed

import android.app.AndroidAppHelper
import android.content.ClipData
import android.content.Intent
import android.os.Binder
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.Executors

/**
 * LSPosed hook inside system_server (scope: android).
 * Strictly read-only and non-blocking: reads only in-memory item.text and
 * dispatches the broadcast on a background thread outside ClipboardService's mLock.
 */
class ClipboardHookEntry : IXposedHookLoadPackage {

    companion object {
        const val ACTION_XPOSED_CLIP = "com.hx.phonesync.ACTION_XPOSED_CLIP"
        const val EXTRA_TEXT = "text"
        const val TARGET_PKG = "com.hx.phonesync"

        private val dispatchExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "phonesync-xposed-dispatch").apply { isDaemon = true }
        }

        @Volatile
        private var lastText: String = ""

        @Volatile
        private var lastTs: Long = 0L
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android") return

        val cls = runCatching {
            XposedHelpers.findClass("com.android.server.clipboard.ClipboardService", lpparam.classLoader)
        }.getOrNull() ?: run {
            XposedBridge.log("PhoneSyncXposed: ClipboardService not found")
            return
        }

        val hooked = XposedBridge.hookAllMethods(cls, "setPrimaryClipInternalLocked", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val clip = param.args.firstOrNull { it is ClipData } as? ClipData ?: return
                    if (clip.itemCount <= 0) return

                    // Skip clips written by PhoneSync itself to prevent PC->Phone->PC echo loops.
                    val callerPkg = param.args.firstOrNull { it is String } as? String
                    if (callerPkg == TARGET_PKG) return

                    // Only read in-memory plain text; never call coerceToText() inside mLock!
                    val item = clip.getItemAt(0) ?: return
                    val text = item.text?.toString() ?: return
                    if (text.isEmpty()) return

                    val now = System.currentTimeMillis()
                    if (text == lastText && now - lastTs < 800L) return
                    lastText = text
                    lastTs = now

                    // Dispatch asynchronously so ClipboardService mLock is released immediately.
                    dispatchExecutor.execute {
                        try {
                            val ctx = AndroidAppHelper.currentApplication() ?: return@execute
                            val intent = Intent(ACTION_XPOSED_CLIP).apply {
                                setPackage(TARGET_PKG)
                                putExtra(EXTRA_TEXT, text)
                                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                            }
                            val token = Binder.clearCallingIdentity()
                            try {
                                ctx.sendBroadcast(intent)
                            } finally {
                                Binder.restoreCallingIdentity(token)
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("PhoneSyncXposed dispatch err: ${t.message}")
                        }
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("PhoneSyncXposed err: ${t.message}")
                }
            }
        })

        XposedBridge.log("PhoneSyncXposed: hooked ${hooked.size} overload(s) of setPrimaryClipInternalLocked")
    }
}
