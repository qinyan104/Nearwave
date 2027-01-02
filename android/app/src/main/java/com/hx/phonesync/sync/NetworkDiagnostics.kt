package com.hx.phonesync.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import com.hx.phonesync.protocol.ProtocolConstants
import com.hx.phonesync.security.DeviceIdentityManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.TimeUnit

enum class DiagStatus {
    OK, WARN, ERROR
}

data class DiagCheck(
    val id: String,
    val title: String,
    val status: DiagStatus,
    val detail: String,
    val suggestion: String = ""
)

data class DiagReport(
    val durationMs: Long,
    val overall: DiagStatus,
    val summary: String,
    val checks: List<DiagCheck>
) {
    fun toPlainText(): String = buildString {
        appendLine("Nearwave 手机端网络体检 [$overall] ($durationMs ms) — $summary")
        for (c in checks) {
            appendLine("[${c.status}] ${c.title}: ${c.detail}")
            if (c.suggestion.isNotBlank()) {
                appendLine("  建议: ${c.suggestion}")
            }
        }
    }.trimEnd()
}

object NetworkDiagnostics {

    fun run(context: Context, pcIp: String): DiagReport {
        val t0 = System.currentTimeMillis()
        val localIps = collectLocalPrivateIps()
        val checks = listOf(
            checkLocalNetwork(context, localIps),
            checkVpnProxy(context),
            checkLocalFileServer(),
            checkBackgroundAndStorage(context),
            checkPcLink(context, pcIp.trim(), localIps)
        )
        val (overall, summary) = summarizeChecks(checks)
        return DiagReport(
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            overall = overall,
            summary = summary,
            checks = checks
        )
    }

    internal fun summarizeChecks(checks: List<DiagCheck>): Pair<DiagStatus, String> {
        val errs = checks.count { it.status == DiagStatus.ERROR }
        val warns = checks.count { it.status == DiagStatus.WARN }
        return when {
            errs > 0 && warns > 0 -> DiagStatus.ERROR to "发现 $errs 项异常、$warns 项提醒，建议按下方指引处理"
            errs > 0 -> DiagStatus.ERROR to "发现 $errs 项异常，请按下方指引修复"
            warns > 0 -> DiagStatus.WARN to "链路基本可用，有 $warns 项优化提醒"
            else -> DiagStatus.OK to "全部 ${checks.size} 项体检通过，链路状态健康"
        }
    }

    internal fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    internal fun isSameSubnet24(ipA: String, ipB: String): Boolean {
        val a = ipA.split(".")
        val b = ipB.split(".")
        if (a.size != 4 || b.size != 4) return false
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
    }

    internal fun evaluateWifiMetrics(
        localIps: List<String>,
        wifiFreqMhz: Int,
        wifiLinkMbps: Int
    ): DiagCheck {
        if (localIps.isEmpty()) {
            return DiagCheck(
                id = "lan_network",
                title = "局域网 / 热点连接",
                status = DiagStatus.ERROR,
                detail = "未检测到 Wi-Fi 或个人热点局域网 IP",
                suggestion = "请开启 Wi-Fi 与电脑连入同一路由器，或打开手机个人热点供电脑连接"
            )
        }
        val ipLabel = localIps.joinToString(", ")
        if (wifiFreqMhz > 0 && wifiFreqMhz < 3000) {
            val speedStr = if (wifiLinkMbps > 0) " · 协商速率 $wifiLinkMbps Mbps" else ""
            return DiagCheck(
                id = "lan_network",
                title = "局域网 / 热点连接",
                status = DiagStatus.WARN,
                detail = "本机 IP：$ipLabel · 当前连接 2.4 GHz Wi-Fi$speedStr",
                suggestion = "2.4 GHz 频段传输大文件速度较慢，建议改连 5 GHz Wi-Fi 或使用 5 GHz Wi-Fi 6 热点"
            )
        }
        val bandStr = when {
            wifiFreqMhz >= 5925 -> " · 6 GHz"
            wifiFreqMhz >= 4900 -> " · 5 GHz"
            else -> ""
        }
        val speedStr = if (wifiLinkMbps > 0) " · $wifiLinkMbps Mbps" else ""
        return DiagCheck(
            id = "lan_network",
            title = "局域网 / 热点连接",
            status = DiagStatus.OK,
            detail = "本机 IP：$ipLabel$bandStr$speedStr"
        )
    }

    internal fun evaluatePcReachability(
        pcIp: String,
        localIps: List<String>,
        tcpOk: Boolean,
        tcpErr: String?,
        hasTrustedCert: Boolean,
        mtlsOk: Boolean,
        mtlsRttMs: Long,
        mtlsErr: String?
    ): DiagCheck {
        if (pcIp.isBlank()) {
            return DiagCheck(
                id = "pc_link",
                title = "电脑链路与 mTLS 握手",
                status = DiagStatus.WARN,
                detail = "尚未配置电脑 IP",
                suggestion = "请在首页点击「扫码配对」扫描电脑托盘二维码"
            )
        }
        val sameSubnet = localIps.any { isSameSubnet24(it, pcIp) }
        if (!tcpOk) {
            val detail = "无法访问电脑 $pcIp:${ProtocolConstants.CONTROL_PORT}" +
                if (!tcpErr.isNullOrBlank()) "（$tcpErr）" else ""
            val suggestion = if (!sameSubnet && localIps.isNotEmpty()) {
                "手机 (${localIps.first()}) 与电脑 ($pcIp) 不在同一 /24 网段，请确认连接了同一 Wi-Fi，或在首页点击重新扫描发现新 IP"
            } else {
                "同网段端口不可达：请检查①电脑端 咫尺 是否运行；②Windows 防火墙是否放行 48190 端口；③电脑是否开启 TUN 代理；④校园/公司 Wi-Fi 是否开启了 AP 隔离（可改连手机热点）"
            }
            return DiagCheck(
                id = "pc_link",
                title = "电脑链路与 mTLS 握手",
                status = DiagStatus.ERROR,
                detail = detail,
                suggestion = suggestion
            )
        }
        if (!hasTrustedCert) {
            return DiagCheck(
                id = "pc_link",
                title = "电脑链路与 mTLS 握手",
                status = DiagStatus.WARN,
                detail = "电脑端口 $pcIp:${ProtocolConstants.CONTROL_PORT} 可达，但本地无已配对证书",
                suggestion = "请扫描电脑二维码完成 mTLS 证书配对"
            )
        }
        if (!mtlsOk) {
            return DiagCheck(
                id = "pc_link",
                title = "电脑链路与 mTLS 握手",
                status = DiagStatus.ERROR,
                detail = "TCP 端口可达，但 mTLS 1.3 握手失败" + if (!mtlsErr.isNullOrBlank()) "（$mtlsErr）" else "",
                suggestion = "可能是电脑端已吊销本机信任或更换了证书，请在设置中「解除电脑配对」后重新扫码"
            )
        }
        if (mtlsRttMs >= 80L) {
            return DiagCheck(
                id = "pc_link",
                title = "电脑链路与 mTLS 握手",
                status = DiagStatus.WARN,
                detail = "mTLS 1.3 握手正常（$pcIp · 延迟 ${mtlsRttMs} ms，偏高）",
                suggestion = "局域网延迟偏高可能影响 Z:\\ 浏览与大文件传输，请检查是否绕行了代理或信号较弱"
            )
        }
        return DiagCheck(
            id = "pc_link",
            title = "电脑链路与 mTLS 握手",
            status = DiagStatus.OK,
            detail = "mTLS 1.3 握手正常（$pcIp · RTT ${mtlsRttMs} ms）"
        )
    }

    private fun collectLocalPrivateIps(): List<String> {
        val out = linkedSetOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") || name.startsWith("ccmni")) {
                    continue
                }
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (isPrivateIpv4(host)) {
                            out.add(host)
                        }
                    }
                }
            }
        }
        return out.toList()
    }

    @Suppress("DEPRECATION")
    private fun checkLocalNetwork(context: Context, localIps: List<String>): DiagCheck {
        var freq = 0
        var speed = 0
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo
            if (info != null && info.networkId != -1) {
                freq = info.frequency
                speed = info.linkSpeed
            }
        }
        return evaluateWifiMetrics(localIps, freq, speed)
    }

    private fun checkVpnProxy(context: Context): DiagCheck {
        var vpnActive = false
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        vpnActive = true
                        break
                    }
                }
            }
        }
        if (!vpnActive) {
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (nif.isUp && (nif.name.startsWith("tun") || nif.name.startsWith("ppp"))) {
                        vpnActive = true
                        break
                    }
                }
            }
        }
        return if (vpnActive) {
            DiagCheck(
                id = "vpn_proxy",
                title = "手机 VPN / 代理检测",
                status = DiagStatus.WARN,
                detail = "检测到手机正在运行 VPN / 代理隧道",
                suggestion = "部分代理规则会拦截局域网直连或拉低文件传输速率：建议在代理 App 的分应用白名单中放行「咫尺」，并开启「绕过局域网」"
            )
        } else {
            DiagCheck(
                id = "vpn_proxy",
                title = "手机 VPN / 代理检测",
                status = DiagStatus.OK,
                detail = "未检测到活跃 VPN 隧道干扰"
            )
        }
    }

    private fun checkLocalFileServer(): DiagCheck {
        val ok = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", ProtocolConstants.FILE_PORT), 400)
                true
            }
        }.getOrDefault(false)
        return if (ok) {
            DiagCheck(
                id = "file_server",
                title = "本机文件服务 (:${ProtocolConstants.FILE_PORT})",
                status = DiagStatus.OK,
                detail = "PhoneFileServer 正在监听，可响应电脑 Z:\\ 读写请求"
            )
        } else {
            DiagCheck(
                id = "file_server",
                title = "本机文件服务 (:${ProtocolConstants.FILE_PORT})",
                status = DiagStatus.ERROR,
                detail = "端口 ${ProtocolConstants.FILE_PORT} 未在监听",
                suggestion = "后台同步服务可能尚未启动或被系统回收，请返回首页点击「重新连接」拉起服务"
            )
        }
    }

    private fun checkBackgroundAndStorage(context: Context): DiagCheck {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null) {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else true
        val allFilesOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else true

        return when {
            !allFilesOk && !ignoringBattery -> DiagCheck(
                id = "bg_storage",
                title = "后台保活与存储权限",
                status = DiagStatus.WARN,
                detail = "未授予「所有文件访问」权限，且未关闭电池优化",
                suggestion = "授予所有文件权限才能在电脑 Z:\\ 完整访问手机存储；在应用省电策略设为「无限制」可防止锁屏断连"
            )
            !allFilesOk -> DiagCheck(
                id = "bg_storage",
                title = "后台保活与存储权限",
                status = DiagStatus.WARN,
                detail = "后台保活已放行，但缺少「所有文件访问」权限",
                suggestion = "请在设置 -> 通知与媒体权限 中开启所有文件访问，否则电脑 Z:\\ 手机存储将无法列出目录"
            )
            !ignoringBattery -> DiagCheck(
                id = "bg_storage",
                title = "后台保活与存储权限",
                status = DiagStatus.WARN,
                detail = "存储权限正常，但系统电池优化尚未关闭",
                suggestion = "HyperOS / MIUI 锁屏一段时间后可能会冻结后台连接，建议在系统应用信息 -> 省电策略中设为「无限制」"
            )
            else -> DiagCheck(
                id = "bg_storage",
                title = "后台保活与存储权限",
                status = DiagStatus.OK,
                detail = "电池优化已豁免 · 所有文件访问权限正常"
            )
        }
    }

    private fun checkPcLink(context: Context, pcIp: String, localIps: List<String>): DiagCheck {
        if (pcIp.isBlank()) {
            return evaluatePcReachability(pcIp, localIps, false, null, false, false, 0L, null)
        }

        var tcpOk = false
        var tcpErr: String? = null
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(pcIp, ProtocolConstants.CONTROL_PORT), 1500)
                tcpOk = true
            }
        } catch (e: Exception) {
            tcpErr = e.message?.take(42) ?: e.javaClass.simpleName
        }

        if (!tcpOk) {
            return evaluatePcReachability(pcIp, localIps, false, tcpErr, false, false, 0L, null)
        }

        val idMgr = DeviceIdentityManager(context)
        val pcCert = idMgr.loadTrustedPcCert()
        if (pcCert == null) {
            return evaluatePcReachability(pcIp, localIps, true, null, false, false, 0L, null)
        }

        var mtlsOk = false
        var rttMs = 0L
        var mtlsErr: String? = null
        try {
            val localId = idMgr.ensureLocalIdentity()
            val (sslCtx, tm) = idMgr.buildPinnedSSLContext(localId, pcCert)
            val client = OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(1800, TimeUnit.MILLISECONDS)
                .readTimeout(1800, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url("https://$pcIp:${ProtocolConstants.CONTROL_PORT}/api/v1/ping")
                .get()
                .build()
            val t0 = System.currentTimeMillis()
            client.newCall(req).execute().use { resp ->
                rttMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                if (resp.isSuccessful) {
                    mtlsOk = true
                } else {
                    mtlsErr = "HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            mtlsErr = e.message?.take(48) ?: e.javaClass.simpleName
        }

        return evaluatePcReachability(pcIp, localIps, true, null, true, mtlsOk, rttMs, mtlsErr)
    }
}
