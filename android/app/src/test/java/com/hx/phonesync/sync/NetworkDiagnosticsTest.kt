package com.hx.phonesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkDiagnosticsTest {

    @Test
    fun subnetAndPrivateIpHelpers() {
        assertTrue(NetworkDiagnostics.isPrivateIpv4("192.168.1.5"))
        assertTrue(NetworkDiagnostics.isPrivateIpv4("10.24.24.87"))
        assertTrue(NetworkDiagnostics.isPrivateIpv4("172.16.0.1"))
        assertFalse(NetworkDiagnostics.isPrivateIpv4("198.18.0.1"))
        assertFalse(NetworkDiagnostics.isPrivateIpv4("8.8.8.8"))

        assertTrue(NetworkDiagnostics.isSameSubnet24("10.24.24.1", "10.24.24.87"))
        assertFalse(NetworkDiagnostics.isSameSubnet24("192.168.1.5", "192.168.2.5"))
    }

    @Test
    fun wifiMetricsFlags24GhzAndMissingLan() {
        val noIp = NetworkDiagnostics.evaluateWifiMetrics(emptyList(), 0, 0)
        assertEquals(DiagStatus.ERROR, noIp.status)

        val slow24 = NetworkDiagnostics.evaluateWifiMetrics(listOf("192.168.1.10"), 2437, 72)
        assertEquals(DiagStatus.WARN, slow24.status)
        assertTrue(slow24.suggestion.contains("5 GHz"))

        val fast5g = NetworkDiagnostics.evaluateWifiMetrics(listOf("10.24.24.1"), 5180, 1201)
        assertEquals(DiagStatus.OK, fast5g.status)
        assertTrue(fast5g.detail.contains("5 GHz"))
    }

    @Test
    fun pcReachabilityDiagnosesSubnetAndMtlsFailures() {
        val diffSub = NetworkDiagnostics.evaluatePcReachability(
            pcIp = "192.168.50.8",
            localIps = listOf("10.24.24.1"),
            tcpOk = false,
            tcpErr = "timeout",
            hasTrustedCert = true,
            mtlsOk = false,
            mtlsRttMs = 0L,
            mtlsErr = null
        )
        assertEquals(DiagStatus.ERROR, diffSub.status)
        assertTrue(diffSub.suggestion.contains("网段"))

        val mtlsFail = NetworkDiagnostics.evaluatePcReachability(
            pcIp = "10.24.24.87",
            localIps = listOf("10.24.24.1"),
            tcpOk = true,
            tcpErr = null,
            hasTrustedCert = true,
            mtlsOk = false,
            mtlsRttMs = 0L,
            mtlsErr = "SSLHandshakeException"
        )
        assertEquals(DiagStatus.ERROR, mtlsFail.status)
        assertTrue(mtlsFail.suggestion.contains("重新扫码"))

        val ok = NetworkDiagnostics.evaluatePcReachability(
            pcIp = "10.24.24.87",
            localIps = listOf("10.24.24.1"),
            tcpOk = true,
            tcpErr = null,
            hasTrustedCert = true,
            mtlsOk = true,
            mtlsRttMs = 4L,
            mtlsErr = null
        )
        assertEquals(DiagStatus.OK, ok.status)
        assertTrue(ok.detail.contains("4 ms"))
    }

    @Test
    fun summarizeChecksComputesOverallStatus() {
        val (overall, summary) = NetworkDiagnostics.summarizeChecks(
            listOf(
                DiagCheck("a", "A", DiagStatus.OK, "ok"),
                DiagCheck("b", "B", DiagStatus.WARN, "warn"),
                DiagCheck("c", "C", DiagStatus.ERROR, "err")
            )
        )
        assertEquals(DiagStatus.ERROR, overall)
        assertTrue(summary.contains("1 项异常"))
        assertTrue(summary.contains("1 项提醒"))
    }
}
