package com.hx.phonesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnLogFormatTest {

    private val connectedTrace = listOf(
        "[20:39:59.785] Conn: connect ip=10.24.24.87",
        "[20:39:59.788] Conn: openSocket ip=10.24.24.87",
        "[20:39:59.795] Conn: network reconnect ignored (recent attempt)",
        "[20:40:00.003] Conn: connected ip=10.24.24.87"
    )

    @Test
    fun `internal noise is hidden from the user`() {
        val texts = ConnLogFormat.entries(connectedTrace).map { it.text }
        assertEquals(listOf("已连接电脑", "开始连接电脑"), texts)
    }

    @Test
    fun `entries are newest first and keep their time`() {
        val entries = ConnLogFormat.entries(connectedTrace)
        assertEquals("20:40:00", entries.first().time)
        assertEquals("20:39:59", entries.last().time)
    }

    @Test
    fun `summary says connected with the time`() {
        assertEquals("已连接电脑（20:40:00 起）", ConnLogFormat.summary(connectedTrace))
    }

    @Test
    fun `a timeout followed by retries reads as disconnected and reconnecting`() {
        val trace = connectedTrace + listOf(
            "[21:10:33.120] Conn: failure: SocketTimeoutException timeout",
            "[21:10:33.125] Conn: retry in 2000ms (1/6)",
            "[21:10:35.400] Conn: retry in 4000ms (2/6)"
        )
        assertEquals("已断开，正在自动重连（21:10:35 起）", ConnLogFormat.summary(trace))
        val texts = ConnLogFormat.entries(trace).map { it.text }
        assertTrue(texts.contains("连接中断：等待电脑响应超时"))
        assertTrue(texts.contains("2 秒后自动重试（第 1 次）"))
        assertTrue(texts.contains("4 秒后自动重试（第 2 次）"))
    }

    @Test
    fun `auto reconnect paused is reported as paused`() {
        val trace = connectedTrace + listOf(
            "[21:10:33.120] Conn: failure: ConnectException Failed to connect",
            "[21:10:33.125] Conn: retry in 2000ms (1/6)",
            "[21:12:00.000] Conn: auto-reconnect paused after 6 failures"
        )
        assertEquals("已断开，多次重试未成功，已暂停自动重连（21:12:00）", ConnLogFormat.summary(trace))
    }

    @Test
    fun `a later successful connection clears the disconnected state`() {
        val trace = connectedTrace + listOf(
            "[21:10:33.120] Conn: failure: SocketTimeoutException timeout",
            "[21:10:33.125] Conn: retry in 2000ms (1/6)",
            "[21:10:36.000] Conn: connected ip=10.24.24.87"
        )
        assertEquals("已连接电脑（21:10:36 起）", ConnLogFormat.summary(trace))
    }

    @Test
    fun `close codes are explained`() {
        assertEquals("电脑端主动断开（保留配对）", ConnLogFormat.describe("closed code=1000 reason=manual"))
        assertEquals("连接被关闭（代码 1006）", ConnLogFormat.describe("closed code=1006 reason=going away"))
    }

    @Test
    fun `failure reasons are mapped to plain words`() {
        assertEquals("连接中断：连不上电脑（电脑端没开或不在同一网络）",
            ConnLogFormat.describe("failure: ConnectException Failed to connect to /10.24.24.87"))
        assertEquals("连接中断：证书校验未通过",
            ConnLogFormat.describe("failure: SSLHandshakeException chain validation failed"))
        assertEquals("连接中断：连接被重置",
            ConnLogFormat.describe("failure: EOFException null"))
        assertEquals("连接中断：网络异常",
            ConnLogFormat.describe("failure: IOException something odd"))
    }

    @Test
    fun `connection origin is named`() {
        assertEquals("手动连接电脑", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=manual"))
        assertEquals("开机后自动连接电脑", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=boot"))
        assertEquals("电脑端发起连接", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=pc"))
        assertEquals("配对完成后连接电脑", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=pair"))
        assertEquals("自动连接电脑", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=auto"))
        assertEquals("打开应用时自动连接", ConnLogFormat.describe("connect ip=10.24.24.87 trigger=app"))
    }

    @Test
    fun `manual disconnect is recorded and ends the connected state`() {
        val trace = connectedTrace + listOf("[21:20:00.000] Conn: disconnected manual")
        assertEquals("已手动断开，不会自动重连（21:20:00）", ConnLogFormat.summary(trace))
        assertTrue(ConnLogFormat.entries(trace).first().text == "已手动断开")
    }

    @Test
    fun `service stop and later manual connect both show up`() {
        val trace = connectedTrace + listOf(
            "[21:21:00.000] Conn: service stopped",
            "[21:22:00.000] Conn: connect ip=10.24.24.87 trigger=manual",
            "[21:22:00.200] Conn: connected ip=10.24.24.87"
        )
        val texts = ConnLogFormat.entries(trace).map { it.text }
        assertTrue(texts.contains("后台服务停止，连接中断"))
        assertTrue(texts.contains("手动连接电脑"))
        assertEquals("已连接电脑（21:22:00 起）", ConnLogFormat.summary(trace))
    }

    @Test
    fun `no trace means no summary`() {
        assertNull(ConnLogFormat.summary(emptyList()))
        assertNull(ConnLogFormat.summary(listOf("[20:00:00.000] Conn: openSocket ip=1.2.3.4")))
    }

    @Test
    fun `peer normal close 1000 is summarized as peer disconnect not reconnecting`() {
        val trace = connectedTrace + listOf("[21:25:00.000] Conn: closed code=1000 reason=manual")
        assertEquals("电脑端已主动断开，不会自动重连（21:25:00）", ConnLogFormat.summary(trace))
    }

    @Test
    fun `revoked certificate is recorded and summarized`() {
        val trace = connectedTrace + listOf("[21:26:00.000] Conn: revoked: bad_certificate")
        assertEquals("已被电脑端吊销，请重新扫码配对（21:26:00）", ConnLogFormat.summary(trace))
        assertEquals("连接被电脑端吊销（请重新扫码配对）", ConnLogFormat.entries(trace).first().text)
    }

    @Test
    fun `discovered new pc ip during reconnect is explained`() {
        assertEquals("检测到电脑新 IP，已自动切换", ConnLogFormat.describe("discovered new ip=192.168.1.99 (was 192.168.1.50)"))
    }
}
