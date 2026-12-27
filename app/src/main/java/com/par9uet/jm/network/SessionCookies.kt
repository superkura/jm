package com.par9uet.jm.network

import okhttp3.Cookie
import okhttp3.HttpUrl
import java.net.HttpCookie

/**
 * 登录会话（`AVS`）相关的 cookie 规则。
 *
 * 禁漫的登录接口不会通过 `Set-Cookie` 下发会话，而是在响应体里返回会话串 `s`，
 * 由客户端自己写成 `AVS` cookie。内置 SDK 只把它放进内存 cookie jar（域=登录时的线路），
 * 所以收藏等账号接口一旦落到别的线路、或应用重启后 jar 重建，就会变成未登录（HTTP 401）。
 * 这里把会话 cookie 落到持久化存储，并允许它跨线路携带。
 */
internal object SessionCookies {

    const val SESSION_COOKIE_NAME = "AVS"

    private fun Cookie.isLive(now: Long): Boolean = expiresAt > now && name.isNotBlank()

    private fun Cookie.isSession(): Boolean = name.equals(SESSION_COOKIE_NAME, ignoreCase = true)

    /**
     * 选出这次请求要带的 cookie：
     * 1. 丢弃过期项；
     * 2. 域匹配的排前面（路径越长越优先），同名只保留第一个；
     * 3. 域不匹配的会话 cookie 作为兜底带上，避免收藏请求换线路后掉登录。
     */
    fun selectForRequest(cookies: List<Cookie>, url: HttpUrl, now: Long): List<Cookie> {
        val live = cookies.filter { it.isLive(now) }
        val matched = live.filter { it.matches(url) }.sortedByDescending { it.path.length }
        val portable = live.filter { !it.matches(url) && it.isSession() }
        return (matched + portable).distinctBy { it.name.lowercase() }
    }

    /** 合并新收到的 cookie；出现新的会话 cookie 时，旧的会话 cookie 全部作废。 */
    fun merge(existing: List<Cookie>, incoming: List<Cookie>, now: Long): List<Cookie> {
        val merged = (existing + incoming)
            .filter { it.isLive(now) }
            .associateBy { Triple(it.domain, it.path, it.name) }
            .values
            .toList()
        val newestSession = incoming.lastOrNull { it.isSession() && it.isLive(now) } ?: return merged
        return merged.filter { cookie ->
            !cookie.isSession() ||
                (cookie.domain == newestSession.domain && cookie.path == newestSession.path)
        }
    }

    fun sessionCookie(token: String, host: String): Cookie? {
        if (token.isBlank() || host.isBlank()) return null
        return runCatching {
            Cookie.Builder()
                .name(SESSION_COOKIE_NAME)
                .value(token)
                .domain(host.trim().removePrefix("."))
                .path("/")
                .build()
        }.getOrNull()
    }

    fun header(cookies: List<Cookie>): String =
        cookies.joinToString("; ") { "${it.name}=${it.value}" }

    /** 把 SDK cookie jar（java.net）里的 cookie 转成 OkHttp cookie，用于把会话同步到持久化存储。 */
    fun fromJarCookie(cookie: HttpCookie): Cookie? {
        val domain = cookie.domain?.trim()?.removePrefix(".").orEmpty()
        if (cookie.name.isNullOrBlank() || domain.isBlank()) return null
        return runCatching {
            Cookie.Builder()
                .name(cookie.name)
                .value(cookie.value.orEmpty())
                .domain(domain)
                .path(cookie.path?.takeIf { it.isNotBlank() } ?: "/")
                .apply {
                    when {
                        cookie.maxAge > 0 -> expiresAt(System.currentTimeMillis() + cookie.maxAge * 1_000L)
                        cookie.maxAge == 0L -> expiresAt(1L)
                    }
                    if (cookie.secure) secure()
                }
                .build()
        }.getOrNull()
    }
}

/** 记录最近一次登录请求实际落在哪条线路上，用于给会话 cookie 定域。 */
internal object ApiSessionTracker {
    @Volatile
    var lastLoginHost: String? = null
}
