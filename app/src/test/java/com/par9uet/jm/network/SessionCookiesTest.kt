package com.par9uet.jm.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCookiesTest {

    private val now = 1_700_000_000_000L

    private fun cookie(
        name: String,
        value: String,
        domain: String,
        path: String = "/",
        expiresAt: Long = Long.MAX_VALUE,
    ) = Cookie.Builder()
        .name(name)
        .value(value)
        .domain(domain)
        .path(path)
        .expiresAt(expiresAt)
        .build()

    @Test
    fun sessionCookieIsCarriedToAnotherLine() {
        val url = "https://www.cdngwc.net/favorite?page=1".toHttpUrl()
        val selected = SessionCookies.selectForRequest(
            listOf(cookie("AVS", "session-token", "www.cdnutc.club")),
            url,
            now,
        )
        assertEquals(listOf("AVS"), selected.map { it.name })
        assertEquals("session-token", selected.first().value)
    }

    @Test
    fun hostMatchedCookieWinsOverPortableSession() {
        val url = "https://www.cdngwc.net/favorite".toHttpUrl()
        val selected = SessionCookies.selectForRequest(
            listOf(
                cookie("AVS", "other-line", "www.cdnutc.club"),
                cookie("AVS", "this-line", "www.cdngwc.net"),
            ),
            url,
            now,
        )
        assertEquals(1, selected.size)
        assertEquals("this-line", selected.first().value)
    }

    @Test
    fun expiredAndForeignCookiesAreDropped() {
        val url = "https://www.cdngwc.net/favorite".toHttpUrl()
        val selected = SessionCookies.selectForRequest(
            listOf(
                cookie("AVS", "expired", "www.cdngwc.net", expiresAt = now - 1),
                cookie("cf_clearance", "other-domain", "www.cdnutc.club"),
                cookie("ipcountry", "JP", "www.cdngwc.net"),
            ),
            url,
            now,
        )
        assertEquals(listOf("ipcountry"), selected.map { it.name })
    }

    @Test
    fun newSessionInvalidatesOldOnes() {
        val merged = SessionCookies.merge(
            existing = listOf(
                cookie("AVS", "old", "www.cdnutc.club"),
                cookie("ipcountry", "JP", "www.cdngwc.net"),
            ),
            incoming = listOf(cookie("AVS", "new", "www.cdngwc.net")),
            now = now,
        )
        assertEquals(1, merged.count { it.name == "AVS" })
        assertEquals("new", merged.first { it.name == "AVS" }.value)
        assertTrue(merged.any { it.name == "ipcountry" })
    }

    @Test
    fun mergeKeepsSameDomainUpdates() {
        val merged = SessionCookies.merge(
            existing = listOf(cookie("ipcountry", "JP", "www.cdngwc.net")),
            incoming = listOf(cookie("ipcountry", "CN", "www.cdngwc.net")),
            now = now,
        )
        assertEquals(1, merged.size)
        assertEquals("CN", merged.first().value)
    }

    @Test
    fun sessionCookieBuilderRejectsBlankInput() {
        assertEquals(null, SessionCookies.sessionCookie("", "www.cdngwc.net"))
        assertEquals(null, SessionCookies.sessionCookie("token", " "))
        val built = SessionCookies.sessionCookie("token", ".www.cdngwc.net")
        assertEquals("www.cdngwc.net", built?.domain)
    }

    @Test
    fun headerJoinsPairs() {
        val header = SessionCookies.header(
            listOf(
                cookie("AVS", "token", "www.cdngwc.net"),
                cookie("ipcountry", "JP", "www.cdngwc.net"),
            ),
        )
        assertEquals("AVS=token; ipcountry=JP", header)
    }
}
