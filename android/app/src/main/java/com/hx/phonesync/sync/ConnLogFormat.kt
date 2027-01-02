package com.hx.phonesync.sync

/**
 * Turns the raw `Conn:` trace into plain-language lines a non-engineer can read.
 * Internal noise (openSocket, ignored network callbacks) is dropped.
 */
object ConnLogFormat {

    data class Entry(val time: String, val text: String)

    private val LINE = Regex("""^\[(\d{2}:\d{2}:\d{2})\.\d{3}]\s*Conn:\s*(.*)$""")

    /** Friendly entries, newest first. */
    fun entries(raw: List<String>): List<Entry> =
        raw.mapNotNull { line ->
            val m = LINE.find(line) ?: return@mapNotNull null
            val msg = m.groupValues[2].trim()
            val text = describe(msg) ?: return@mapNotNull null
            Entry(m.groupValues[1], text)
        }.reversed()

    /** One-line state summary for the top of the page; null when there is nothing to say. */
    fun summary(raw: List<String>): String? {
        var state: String? = null
        var time: String? = null
        for (line in raw) {
            val m = LINE.find(line) ?: continue
            val msg = m.groupValues[2].trim()
            when {
                msg.startsWith("connected") -> { state = "connected"; time = m.groupValues[1] }
                msg.startsWith("failure:") -> { state = "reconnecting"; time = m.groupValues[1] }
                msg.startsWith("closed code=1000") -> { state = "peer_manual"; time = m.groupValues[1] }
                msg.startsWith("closed code=") -> { state = "reconnecting"; time = m.groupValues[1] }
                msg.startsWith("retry in") -> { state = "reconnecting"; time = m.groupValues[1] }
                msg.startsWith("auto-reconnect paused") -> { state = "paused"; time = m.groupValues[1] }
                msg.startsWith("disconnected manual") -> { state = "manual"; time = m.groupValues[1] }
                msg.startsWith("revoked:") -> { state = "revoked"; time = m.groupValues[1] }
                msg.startsWith("service stopped") -> { state = "stopped"; time = m.groupValues[1] }
            }
        }
        val t = time ?: return null
        return when (state) {
            "connected" -> "已连接电脑（$t 起）"
            "reconnecting" -> "已断开，正在自动重连（$t 起）"
            "paused" -> "已断开，多次重试未成功，已暂停自动重连（$t）"
            "manual" -> "已手动断开，不会自动重连（$t）"
            "peer_manual" -> "电脑端已主动断开，不会自动重连（$t）"
            "revoked" -> "已被电脑端吊销，请重新扫码配对（$t）"
            "stopped" -> "连接已中断（后台服务在 $t 停止）"
            else -> null
        }
    }

    fun describe(msg: String): String? = when {
        msg.startsWith("connected") -> "已连接电脑"
        msg.startsWith("connect ignored") -> null
        msg.startsWith("connect ") -> connectLabel(msg)
        msg.startsWith("disconnected manual") -> "已手动断开"
        msg.startsWith("revoked:") -> "连接被电脑端吊销（请重新扫码配对）"
        msg.startsWith("service stopped") -> "后台服务停止，连接中断"
        msg.startsWith("openSocket") -> null
        msg.startsWith("network reconnect ignored") -> null
        msg == "network reconnect" -> "网络变化，重新连接"
        msg.startsWith("discovered new ip=") -> "检测到电脑新 IP，已自动切换"
        msg.startsWith("failure:") -> "连接中断：" + reason(msg.removePrefix("failure:").trim())
        msg.startsWith("closed code=") -> closed(msg)
        msg.startsWith("retry in") -> retry(msg)
        msg.startsWith("auto-reconnect paused") -> "多次重试失败，已暂停自动重连"
        else -> null
    }

    /** "connect ip=… trigger=manual" → what the user actually did. */
    private fun connectLabel(msg: String): String {
        val trigger = msg.substringAfter("trigger=", "").substringBefore(' ').trim()
        return when (trigger) {
            "manual" -> "手动连接电脑"
            "pair" -> "配对完成后连接电脑"
            "boot" -> "开机后自动连接电脑"
            "restart" -> "后台服务恢复，自动连接电脑"
            "pc" -> "电脑端发起连接"
            "auto" -> "自动连接电脑"
            "app" -> "打开应用时自动连接"
            else -> "开始连接电脑"
        }
    }

    private fun reason(raw: String): String {
        val token = raw.substringBefore(' ')
        val message = raw.substringAfter(' ', "")
        return when {
            token.contains("HeartbeatTimeout") -> if (message.isNotBlank()) message else "心跳超时"
            token.contains("SocketTimeoutException") -> "等待电脑响应超时"
            token.contains("ConnectException") -> "连不上电脑（电脑端没开或不在同一网络）"
            token.contains("SSLHandshakeException") || token.contains("SSLException") -> "证书校验未通过"
            token.contains("UnknownHostException") -> "找不到网络地址"
            token.contains("EOFException") -> "连接被重置"
            message.contains("timeout", ignoreCase = true) -> "等待电脑响应超时"
            message.contains("refused", ignoreCase = true) -> "电脑端拒绝连接"
            else -> "网络异常"
        }
    }

    private fun closed(msg: String): String {
        val code = msg.substringAfter("code=").substringBefore(' ').toIntOrNull()
        return when (code) {
            1000 -> "电脑端主动断开（保留配对）"
            1001 -> "电脑端正在关闭"
            null -> "连接已关闭"
            else -> "连接被关闭（代码 $code）"
        }
    }

    private fun retry(msg: String): String {
        // "retry in 2000ms (1/6)"
        val ms = msg.substringAfter("retry in ").substringBefore('m').toLongOrNull() ?: 0L
        val attempt = msg.substringAfter("(").substringBefore('/')
        val sec = (ms / 1000).coerceAtLeast(1)
        return "${sec} 秒后自动重试（第 ${attempt} 次）"
    }
}
