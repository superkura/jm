package com.par9uet.jm.network

import com.google.gson.JsonParser
import com.par9uet.jm.utils.applyTlsCompat
import io.github.jukomu.jmcomic.core.crypto.JmCryptoTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Reads the API domain list published by the official announcement endpoints.
 *
 * The built-in domain list goes stale whenever the site rotates its CDN hosts.
 * The app used to skip the SDK's own refresh, so a rotated set of domains could
 * never be discovered and every line looked broken. The payload is the same
 * AES-encrypted JSON the SDK reads, so the app can follow rotations on its own.
 */
class OfficialApiDomainUpdater(
    private val dohManager: DohManager,
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .dns(dohManager)
            .applyTlsCompat()
            .build()
    }

    /** Returns `https://host` entries, or an empty list when no endpoint answers. */
    suspend fun fetchDomains(): List<String> = withContext(Dispatchers.IO) {
        for (url in ANNOUNCEMENT_URLS) {
            val domains = runCatching {
                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    if (!response.isSuccessful) return@use emptyList()
                    val body = response.body?.string()?.trim().orEmpty()
                    if (body.isEmpty()) return@use emptyList()
                    parse(JmCryptoTool.decryptApiResponse(body, "", ANNOUNCEMENT_SECRET))
                }
            }.getOrDefault(emptyList())
            if (domains.isNotEmpty()) return@withContext domains
        }
        emptyList()
    }

    private fun parse(json: String): List<String> = runCatching {
        val servers = JsonParser.parseString(json).asJsonObject.getAsJsonArray("Server")
            ?: return@runCatching emptyList()
        servers.mapNotNull { it.asString?.trim()?.takeIf(String::isNotBlank) }
            .map { if (it.startsWith("https://") || it.startsWith("http://")) it.trimEnd('/') else "https://$it" }
            .distinct()
    }.getOrDefault(emptyList())

    private companion object {
        const val ANNOUNCEMENT_SECRET = "diosfjckwpqpdfjkvnqQjsik"
        val ANNOUNCEMENT_URLS = listOf(
            "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
            "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
            "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
        )
    }
}
