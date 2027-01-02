package com.hx.phonesync.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAlbumScannerTest {

    @Test
    fun normalizeAndFriendlyNames() {
        assertEquals("DCIM/Camera", MediaAlbumScanner.normalizeRelDir("/DCIM\\Camera/"))
        assertEquals("相机", MediaAlbumScanner.friendlyAlbumName("DCIM/Camera", "Camera"))
        assertEquals("截屏", MediaAlbumScanner.friendlyAlbumName("Pictures/Screenshots", "Screenshots"))
        assertEquals("录屏", MediaAlbumScanner.friendlyAlbumName("DCIM/ScreenRecorder", "ScreenRecorder"))
        assertEquals("微信图片", MediaAlbumScanner.friendlyAlbumName("Pictures/WeiXin", "WeiXin"))
        assertEquals("小红书", MediaAlbumScanner.friendlyAlbumName("Pictures/RedBook", "RedBook"))
        assertEquals("旅行", MediaAlbumScanner.friendlyAlbumName("Pictures/Trip", "旅行"))
    }

    @Test
    fun ignoresHiddenAndPrivatePaths() {
        assertTrue(MediaAlbumScanner.isIgnoredRelPath("Android/data/com.tencent.mm/files"))
        assertTrue(MediaAlbumScanner.isIgnoredRelPath("DCIM/.thumbnails"))
        assertTrue(MediaAlbumScanner.isIgnoredRelPath(""))
        assertFalse(MediaAlbumScanner.isIgnoredRelPath("DCIM/Camera"))
        assertFalse(MediaAlbumScanner.isIgnoredRelPath("Download/WeiXin"))
    }

    @Test
    fun priorityOrdersCoreAlbumsFirst() {
        assertTrue(MediaAlbumScanner.albumPriority("DCIM/Camera") < MediaAlbumScanner.albumPriority("Pictures/Screenshots"))
        assertTrue(MediaAlbumScanner.albumPriority("Pictures/Screenshots") < MediaAlbumScanner.albumPriority("DCIM/ScreenRecorder"))
        assertTrue(MediaAlbumScanner.albumPriority("DCIM/ScreenRecorder") < MediaAlbumScanner.albumPriority("Pictures/Custom"))
    }
}
