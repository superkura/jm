package com.par9uet.jm.repository.impl

import com.par9uet.jm.data.models.apiDomainsForRouting
import com.par9uet.jm.network.DohManager
import com.par9uet.jm.network.SessionCookies
import com.par9uet.jm.retrofit.BUILTIN_TOKEN_SECRET
import com.par9uet.jm.retrofit.interceptor.isUsableChapterTemplatePayload
import com.par9uet.jm.storage.CookieStorage
import com.par9uet.jm.store.LocalSettingManager
import com.par9uet.jm.utils.applyTlsCompat
import com.par9uet.jm.utils.log
import io.github.jukomu.jmcomic.api.enums.ClientType
import io.github.jukomu.jmcomic.core.client.impl.JmApiClient
import io.github.jukomu.jmcomic.core.config.JmConfiguration
import io.github.jukomu.jmcomic.core.constant.JmConstants
import io.github.jukomu.jmcomic.core.crypto.JmCryptoTool
import io.github.jukomu.jmcomic.core.net.OkHttpBuilder
import io.github.jukomu.jmcomic.core.net.interceptor.RetryAndDomainRedirectInterceptor
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.CookieManager
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Shares the SDK session and cookie state while routing API requests in the app. */
class EmbeddedClientManager(
    private val cookieStorage: CookieStorage,
    private val dohManager: DohManager,
    private val localSettingManager: LocalSettingManager,
) {
    private val favoriteOrder = ThreadLocal<String>()
    private val backgroundTraffic = ThreadLocal<Boolean>()
    private val lastApiRequestDomain = ThreadLocal<String>()
    private val trackingHostOverride = ThreadLocal<String>()
    @Volatile private var authenticatedHost: String? = null

    fun <T> withTrackingHost(host: String, action: () -> T): T {
        val previous = trackingHostOverride.get()
        trackingHostOverride.set(host)
        return try {
            action()
        } finally {
            if (previous == null) trackingHostOverride.remove() else trackingHostOverride.set(previous)
        }
    }

    fun trackingHosts(endpoint: String): List<String> =
        orderedHosts(endpoint, authenticatedHost).take(3)

    fun historyHosts(): List<String> {
        val endpoint = JmConstants.API_HISTORY_LIST
        val configured = configuredApiHosts()
        val primary = orderedHosts(endpoint, authenticatedHost, configured).take(3)
        if (!localSettingManager.localSettingState.value.apiAutoRoutingEnabled) return primary
        val sdkFallback = JmConstants.DEFAULT_API_DOMAINS.filterNot { it in configured }
        return primary + orderedHosts(endpoint, authenticatedHost, sdkFallback).take(3)
    }

    fun rememberAuthenticatedHost() {
        authenticatedHost = lastApiRequestDomain.get()
        syncSessionCookiesFromJar()
    }

    /**
     * SDK 登录后把会话 cookie（AVS）写进内存 cookie jar，域为登录时的线路。
     * 持久化一份到应用存储，收藏等账号接口换线路或重启后仍然带得上会话。
     */
    private fun syncSessionCookiesFromJar() {
        val manager = sdkCookieManager ?: return
        val jarCookies = runCatching {
            manager.cookieStore.cookies.mapNotNull { SessionCookies.fromJarCookie(it) }
        }.getOrNull().orEmpty()
        val sessions = jarCookies.filter { it.name.equals(SessionCookies.SESSION_COOKIE_NAME, ignoreCase = true) }
        if (sessions.isEmpty()) return
        synchronized(cookieStorage) {
            cookieStorage.set(
                SessionCookies.merge(cookieStorage.get(), sessions, System.currentTimeMillis()),
            )
        }
    }

    private fun jarCookies(url: HttpUrl): List<Cookie> {
        val manager = sdkCookieManager ?: return emptyList()
        return runCatching {
            manager.cookieStore.get(url.toUri()).mapNotNull { SessionCookies.fromJarCookie(it) }
        }.getOrDefault(emptyList())
    }

    @Volatile private var sdkCookieManager: CookieManager? = null
    private val transportCooldowns = ConcurrentHashMap<String, Long>()
    private val endpointCooldowns = ConcurrentHashMap<Pair<String, String>, Long>()
    private val lastSuccessfulEndpoints = ConcurrentHashMap<String, String>()
    private val routeLogTimes = ConcurrentHashMap<Pair<String, String>, Long>()
    private data class Clients(val sdk: JmApiClient, val accountHttp: OkHttpClient)
    private val clients by lazy { createClients() }

    fun getClient(): JmApiClient = clients.sdk

    internal fun accountRequest(
        endpoint: String,
        query: Pair<String, String>? = null,
        form: FormBody? = null,
    ): EmbeddedAccountPayload {
        val host = checkNotNull(trackingHostOverride.get())
        val url = HttpUrl.Builder().scheme("https").host(host).addPathSegment(endpoint).apply {
            query?.let { addQueryParameter(it.first, it.second) }
        }.build()
        val timestamp = (System.currentTimeMillis() / 1_000).toString()
        val token = JmCryptoTool.generateToken(
            timestamp, BUILTIN_TOKEN_SECRET, if (form == null) "" else JmConstants.APP_VERSION,
        )
        val request = Request.Builder().url(url)
            .header("token", token[0])
            .header("tokenparam", token[1])
            .header("Cache-Control", "no-cache, no-store")
            .apply { if (form != null) post(form) }
            .build()
        return clients.accountHttp.newCall(request).execute().use { response ->
            EmbeddedAccountPayload.parse(response.code, response.body?.string().orEmpty(), timestamp)
        }
    }

    fun lastApiRequestDomain(): String? = lastApiRequestDomain.get()

    fun clearLastApiRequestDomain() = lastApiRequestDomain.remove()

    fun reportTrackingDecodeFailure(domain: String, endpoint: String) =
        markUnavailable(domain, endpoint, transportFailure = false)

    fun <T> withFavoriteOrder(order: String, block: () -> T): T {
        val previous = favoriteOrder.get()
        favoriteOrder.set(order)
        return try {
            block()
        } finally {
            if (previous == null) favoriteOrder.remove() else favoriteOrder.set(previous)
        }
    }

    fun <T> withBackgroundTraffic(block: () -> T): T {
        val previous = backgroundTraffic.get()
        backgroundTraffic.set(true)
        return try {
            block()
        } finally {
            if (previous == null) backgroundTraffic.remove() else backgroundTraffic.set(previous)
        }
    }

    private fun createClients(): Clients {
        val config = JmConfiguration.Builder()
            .clientType(ClientType.API)
            .timeout(Duration.ofSeconds(8))
            .imageTimeout(Duration.ofSeconds(60))
            .downloadThreadPoolSize(2)
            .retryTimes(0)
            .apiDomains(configuredApiHosts())
            .build()
        val context = OkHttpBuilder.build(config)
        sdkCookieManager = context.cookieManager
        val http = context.client.newBuilder()
            .dns(dohManager)
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            // routeRequest may try up to three hosts inside one call, each
            // bounded by its own connect/read timeouts (login: 5s/10s). The
            // call-level budget must cover the whole failover, or the second
            // host is cancelled before it can answer.
            .callTimeout(35, TimeUnit.SECONDS)
            .applyTlsCompat()
            .apply { interceptors().removeAll { it is RetryAndDomainRedirectInterceptor } }
            .addInterceptor(::routeRequest)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val now = System.currentTimeMillis()
                // 持久化会话优先于 SDK jar：SDK 只在登录线路的域下持有 AVS，
                // 换线路后 jar 里没有会话，账号接口就会 401。
                val stored = SessionCookies.selectForRequest(cookieStorage.get(), request.url, now)
                val taken = stored.map { it.name.lowercase() }.toSet()
                val extra = jarCookies(request.url).filter { it.name.lowercase() !in taken }
                val cookies = stored + extra
                if (cookies.isEmpty()) {
                    chain.proceed(request)
                } else {
                    chain.proceed(
                        request.newBuilder()
                            .removeHeader("Cookie")
                            .header("Cookie", SessionCookies.header(cookies))
                            .build(),
                    )
                }
            }
            .build()
        // The SDK owns signing, parsers and cookies. Our interceptor handles
        // its bootstrap requests locally and selects hosts for live requests.
        val sdk = JmApiClient(config, http, context.cookieManager, context.domainManager)
            .also { context.domainManager.setInitialized(true) }
        // Scope redirects and retries away from account mutations. A toggle
        // with an ambiguous response must be verified before another write.
        return Clients(sdk, http.newBuilder().followRedirects(false).build())
    }

    private fun configuredApiHosts(): List<String> =
        apiDomainsForRouting(localSettingManager.localSettingState.value)
            .mapNotNull { it.toHttpUrlOrNull()?.host }
            .distinct()

    private fun orderedHosts(
        endpoint: String,
        sessionHost: String? = null,
        hosts: List<String> = configuredApiHosts(),
    ): List<String> {
        val now = System.nanoTime()
        val available = hosts.filter {
            now >= (transportCooldowns[it] ?: now) &&
                now >= (endpointCooldowns[it to endpoint] ?: now)
        }
        if (available.isEmpty()) return hosts.minByOrNull {
            maxOf(transportCooldowns[it] ?: now, endpointCooldowns[it to endpoint] ?: now)
        }?.let(::listOf).orEmpty()
        val sessionFirst = listOfNotNull(sessionHost).filter { it in available }
        // Hosts arrive in the persisted route order (measured latency order in
        // auto mode). Do not pin the host that last answered this endpoint in
        // front of it, or a re-measured faster line would never be used again.
        return (sessionFirst + available).distinct()
    }

    /** Drops runtime route state so a freshly measured line order takes effect immediately. */
    fun resetRouteState() {
        transportCooldowns.clear()
        endpointCooldowns.clear()
        lastSuccessfulEndpoints.clear()
    }

    private fun routeRequest(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val endpoint = original.url.encodedPath.trim('/')
        if (original.method == "HEAD" && endpoint == JmConstants.API_SETTING) {
            // This SDK probe only updates SDK counters, which our router does
            // not use. Keep initialization local while preserving its lifecycle.
            return Response.Builder()
                .request(original)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        if (JmConstants.API_URL_DOMAIN_SERVER_LIST.any { it.toHttpUrlOrNull() == original.url }) {
            throw IOException("地址由应用管理，跳过 SDK 域名列表更新")
        }
        // Login is a POST, but it is safe to resend on another host: a wrong
        // password is rejected deterministically and a timeout carries no
        // session side effect. Without failover a single slow host (the login
        // endpoint takes 5-7s on some CDN edges) failed the whole login with
        // "Request failed due to I/O error".
        val isLogin = endpoint == JmConstants.API_LOGIN
        val canRetry = original.method == "GET" || isLogin
        val background = backgroundTraffic.get() == true || endpoint == JmConstants.API_SETTING
        val historyRead = canRetry && endpoint == JmConstants.API_HISTORY_LIST
        val requestedPage = original.url.queryParameter("page").takeIf { historyRead }
        val requestContext = if (historyRead) " page=${requestedPage ?: "-"}" else ""
        // A logged-in SDK request may have a fixed login host. Prefer the host
        // that actually authenticated this session on account reads and writes,
        // so the session cookie is valid there; fall back to the SDK's host.
        val accountEndpoint = !canRetry || endpoint !in PUBLIC_READS
        val sessionHost = if (accountEndpoint) authenticatedHost ?: original.url.host else null
        val trackingHost = trackingHostOverride.get()
        val hosts = (trackingHost?.let(::listOf) ?: orderedHosts(endpoint, sessionHost))
            .take(if (!canRetry) 1 else if (background) 2 else 3)
        var lastError: IOException? = null
        val failures = mutableListOf<String>()
        for (host in hosts) {
            val base = original.url.newBuilder().host(host)
            if (endpoint == JmConstants.API_FAVORITE && canRetry) {
                base.setQueryParameter("o", favoriteOrder.get() ?: "mr")
            }
            val targetUrl = base.build()
            val request = original.newBuilder()
                .url(targetUrl)
                // The SDK sets gzip, deflate explicitly, which disables
                // OkHttp's transparent decompression. Inspect decoded bytes.
                .removeHeader("Accept-Encoding")
                .header("Host", host)
                .header("Authority", host)
                .header("Origin", "https://$host")
                .header("Referer", "https://$host")
                .apply {
                    if (historyRead) header("Cache-Control", "no-cache, no-store")
                    val cookies = SessionCookies.selectForRequest(
                        cookieStorage.get(),
                        targetUrl,
                        System.currentTimeMillis(),
                    )
                    if (cookies.isNotEmpty()) header("Cookie", SessionCookies.header(cookies))
                }
                .build()
            lastApiRequestDomain.set(host)
            val startedAt = System.nanoTime()
            val response = try {
                // The login edge is much slower than the read endpoints (5-7s
                // on some hosts), so give it room before failing over.
                chain.withConnectTimeout(if (isLogin) 5_000 else 2_500, TimeUnit.MILLISECONDS)
                    .withReadTimeout(
                        when {
                            isLogin -> 10_000
                            background -> 3_000
                            else -> 4_000
                        },
                        TimeUnit.MILLISECONDS,
                    )
                    .proceed(request)
            } catch (error: IOException) {
                if (chain.call().isCanceled()) throw error
                lastError = error
                val reason = error.javaClass.simpleName
                markUnavailable(host, endpoint, transportFailure = true)
                failures += "$host=$reason"
                logRouteFailure(host, endpoint, requestContext, reason, startedAt)
                continue
            }
            val finalUrl = response.request.url
            val finalPage = finalUrl.queryParameter("page").takeIf { historyRead }
            val reason = try {
                if (historyRead && response.isSuccessful &&
                    (finalPage != requestedPage || finalUrl.encodedPath != original.url.encodedPath)
                ) {
                    "HTTP ${response.code} 历史请求重定向后丢失目标页 finalHost=${finalUrl.host} " +
                        "finalPage=${finalPage?.toIntOrNull() ?: "-"}"
                } else {
                    response.routeFailure(endpoint)
                }
            } catch (error: IOException) {
                response.close()
                if (chain.call().isCanceled()) throw error
                lastError = error
                error.javaClass.simpleName
            }
            if (reason != null) {
                response.close()
                markUnavailable(host, endpoint, transportFailure = response.code in setOf(429, 502, 503, 504))
                failures += "$host=$reason"
                logRouteFailure(host, endpoint, requestContext, reason, startedAt)
                continue
            }
            if (response.code == 401 && accountEndpoint && host != hosts.last()) {
                // 账号接口在这条线路上没认出会话：换一条线路再试，而不是直接报 401。
                response.close()
                failures += "$host=HTTP 401"
                logRouteFailure(host, endpoint, requestContext, "HTTP 401 会话未生效", startedAt)
                continue
            }
            saveResponseCookies(response)
            if (response.isSuccessful) {
                endpointCooldowns.remove(host to endpoint)
                val previous = lastSuccessfulEndpoints.put(endpoint, host)
                if (previous != host || historyRead) {
                    val historyResponse = if (historyRead) {
                        " HTTP ${response.code} finalHost=${finalUrl.host}" +
                            " finalPage=${finalPage?.toIntOrNull() ?: "-"}" +
                            " age=${response.header("Age")?.toLongOrNull() ?: "-"}" +
                            " cache=${response.header("CF-Cache-Status")?.take(24) ?: "-"}"
                    } else ""
                    log(TAG, "API /$endpoint$requestContext → $host (${elapsedMillis(startedAt)}ms)$historyResponse")
                }
                if (trackingHost == null && !background && endpoint != JmConstants.API_CHAPTER_VIEW_TEMPLATE &&
                    host != localSettingManager.localSettingState.value.api.toHttpUrlOrNull()?.host
                ) {
                    localSettingManager.recordSuccessfulApiRoute("https://$host")
                }
            }
            return response
        }
        throw IOException(
            "/$endpoint$requestContext 线路请求失败：${failures.joinToString().ifEmpty { "没有可用地址" }}",
            lastError,
        )
    }

    private fun saveResponseCookies(response: Response) {
        val cookies = response.headers("Set-Cookie").mapNotNull { Cookie.parse(response.request.url, it) }
        if (cookies.isEmpty()) return
        synchronized(cookieStorage) {
            cookieStorage.set(SessionCookies.merge(cookieStorage.get(), cookies, System.currentTimeMillis()))
        }
    }

    private fun markUnavailable(host: String, endpoint: String, transportFailure: Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
        if (transportFailure) transportCooldowns[host] = until else endpointCooldowns[host to endpoint] = until
        lastSuccessfulEndpoints.remove(endpoint, host)
    }

    private fun logRouteFailure(
        host: String,
        endpoint: String,
        requestContext: String,
        reason: String,
        startedAt: Long,
    ) {
        val key = host to endpoint
        val now = System.nanoTime()
        val last = routeLogTimes[key]
        if (last != null && now - last < TimeUnit.SECONDS.toNanos(10)) return
        routeLogTimes[key] = now
        log(
            TAG,
            "API /$endpoint$requestContext 请求失败 host=$host reason=$reason elapsed=${elapsedMillis(startedAt)}ms",
        )
    }

    private companion object {
        const val TAG = "EmbeddedClientManager"
        val PUBLIC_READS = setOf("setting", "album", "chapter", "chapter_view_template", "comic_read", "promote", "latest", "search", "categories/filter", "serialization")
    }
}

private val scrambleId = Regex("""\bvar\s+scramble_id\s*=\s*\d+\s*;""")

internal fun isEmbeddedChapterTemplate(bodyPreview: String): Boolean =
    scrambleId.containsMatchIn(bodyPreview) || isUsableChapterTemplatePayload(200, bodyPreview)

private fun Response.routeFailure(endpoint: String): String? {
    if (code in setOf(404, 429, 451) || code >= 500) {
        val requestId = header("x-request-id") ?: header("cf-ray")
        return "HTTP $code contentType=${header("Content-Type") ?: "-"} requestId=${requestId ?: "-"}"
    }
    // A signed JSON 403/401 can report application authorization failures.
    if (!isSuccessful && code != 403) return null
    val preview = peekBody(if (endpoint == JmConstants.API_CHAPTER_VIEW_TEMPLATE) 32_768 else 256).string()
    if (isSuccessful && endpoint == JmConstants.API_CHAPTER_VIEW_TEMPLATE) {
        return if (isEmbeddedChapterTemplate(preview)) null else "HTTP $code 模板缺少章节解码参数"
    }
    // The SDK parses the entire JSON envelope, including business errors.
    // `code` may follow a `data` field larger than the preview window.
    if (preview.trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith('{')) return null
    return "HTTP $code 非 API 响应 type=${header("Content-Type") ?: "-"} " +
        "encoding=${header("Content-Encoding") ?: "identity"}"
}

private fun elapsedMillis(startedAt: Long): Long =
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
