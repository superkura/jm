package com.par9uet.jm.repository

import com.par9uet.jm.repository.impl.describeEmbeddedLoginFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class EmbeddedLoginFailureMessageTest {
    /** Mirrors the SDK wrapping: JmClientException("Request failed due to I/O error", cause). */
    private fun sdkFailure(cause: Throwable): Throwable =
        IllegalStateException("Request failed due to I/O error", IOException(cause))

    @Test
    fun timeoutNamesTheHostAndSuggestsSwitchingRoute() {
        val message = describeEmbeddedLoginFailure(
            sdkFailure(SocketTimeoutException("timeout")),
            host = "www.cdnhjk.net",
        )
        assertTrue(message.startsWith("登录请求超时（线路 www.cdnhjk.net）"))
        assertTrue(message.contains("切换 API 线路"))
        assertTrue(!message.contains("I/O error"))
    }

    @Test
    fun unreachableHostsAreDistinguished() {
        assertTrue(describeEmbeddedLoginFailure(sdkFailure(UnknownHostException("x")), null).startsWith("无法解析 API 域名"))
        assertTrue(describeEmbeddedLoginFailure(sdkFailure(ConnectException("x")), "h").startsWith("无法连接 API 服务器（线路 h）"))
        assertTrue(describeEmbeddedLoginFailure(sdkFailure(SSLHandshakeException("x")), null).startsWith("安全连接失败"))
    }

    @Test
    fun nonTransportFailuresKeepTheOriginalMessage() {
        val error = IllegalStateException("Request failed with code: 401")
        assertEquals("内置API登录失败：Request failed with code: 401", describeEmbeddedLoginFailure(error, "h"))
    }
}
