package com.novavpn.app.network

import android.util.Base64
import com.novavpn.app.model.ServerNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

data class FetchResult(
    val servers: List<ServerNode>,
    val sourceCount: Int,
    val errorMessage: String? = null
)

object ConfigFetcher {

    private const val MAX_PER_COUNTRY = 6

    suspend fun fetchFromGitHub(urls: List<String>): FetchResult = withContext(Dispatchers.IO) {
        val collectedLines = linkedSetOf<String>()
        var successfulSources = 0

        for (urlStr in urls) {
            val body = downloadText(urlStr)
            if (!body.isNullOrBlank()) {
                successfulSources++
                val decoded = decodeIfBase64(body)
                decoded.lines()
                    .map { it.trim() }
                    .filter { isSupportedConfig(it) }
                    .forEach { collectedLines.add(it) }
            }
        }

        if (collectedLines.isEmpty()) {
            return@withContext FetchResult(
                servers = emptyList(),
                sourceCount = successfulSources,
                errorMessage = "اتصال به مخازن گیت‌هاب برقرار نشد. اینترنت یا لینک منابع را بررسی کنید."
            )
        }

        val nlList = mutableListOf<ServerNode>()
        val deList = mutableListOf<ServerNode>()
        val usList = mutableListOf<ServerNode>()
        val seenHostPort = mutableSetOf<String>()

        for ((index, line) in collectedLines.withIndex()) {
            if (nlList.size >= MAX_PER_COUNTRY &&
                deList.size >= MAX_PER_COUNTRY &&
                usList.size >= MAX_PER_COUNTRY
            ) {
                break
            }

            val parsed = parseConfigLine(line, index) ?: continue
            val uniqueKey = "${parsed.countryCode}:${parsed.host}:${parsed.port}"
            if (!seenHostPort.add(uniqueKey)) continue

            when (parsed.countryCode) {
                "NL" -> if (nlList.size < MAX_PER_COUNTRY) nlList.add(parsed)
                "DE" -> if (deList.size < MAX_PER_COUNTRY) deList.add(parsed)
                "US" -> if (usList.size < MAX_PER_COUNTRY) usList.add(parsed)
            }
        }

        val combined = nlList + deList + usList
        if (combined.isEmpty()) {
            return@withContext FetchResult(
                servers = emptyList(),
                sourceCount = successfulSources,
                errorMessage = "کانفیگ معتبری برای هلند، آلمان یا آمریکا پیدا نشد."
            )
        }

        FetchResult(servers = combined, sourceCount = successfulSources)
    }

    // Battery-friendly: limit concurrent sockets to 4
    suspend fun measurePings(servers: List<ServerNode>): List<ServerNode> = coroutineScope {
        val semaphore = Semaphore(4)
        servers.map { server ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val ping = tcpPing(server.host, server.port)
                    server.copy(pingMs = ping)
                }
            }
        }.awaitAll()
    }

    private fun tcpPing(host: String, port: Int, timeoutMs: Int = 2000): Int {
        if (host.isBlank() || port <= 0) return -2
        return try {
            val start = System.currentTimeMillis()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            -2
        }
    }

    private fun downloadText(urlStr: String): String? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 9000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NovaVPN/3.0 (Android)")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeIfBase64(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("://")) return trimmed
        return try {
            val clean = trimmed.filterNot { it.isWhitespace() }
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            val decoded = String(bytes, Charsets.UTF_8)
            if (decoded.contains("://")) decoded else trimmed
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun isSupportedConfig(line: String): Boolean {
        return line.startsWith("vless://", ignoreCase = true) ||
            line.startsWith("trojan://", ignoreCase = true) ||
            line.startsWith("ss://", ignoreCase = true)
    }

    private fun parseConfigLine(line: String, index: Int): ServerNode? {
        val protocol = when {
            line.startsWith("vless://", true) -> "VLESS"
            line.startsWith("trojan://", true) -> "Trojan"
            line.startsWith("ss://", true) -> "Shadowsocks"
            else -> return null
        }

        val hashIdx = line.indexOf('#')
        val rawRemark = if (hashIdx != -1) line.substring(hashIdx + 1) else ""
        val decodedRemark = try {
            URLDecoder.decode(rawRemark, "UTF-8")
        } catch (_: Exception) {
            rawRemark
        }

        val country = detectTargetCountry(decodedRemark) ?: return null
        val (host, port) = extractHostPort(line) ?: return null

        val countryFa = when (country) {
            "NL" -> "هلند"
            "DE" -> "آلمان"
            else -> "آمریکا"
        }
        val flag = when (country) {
            "NL" -> "🇳🇱"
            "DE" -> "🇩🇪"
            else -> "🇺🇸"
        }
        val cityHint = when (country) {
            "NL" -> "آمستردام"
            "DE" -> "فرانکفورت"
            else -> "نیویورک"
        }

        val cleanName = decodedRemark
            .replace(Regex("[\r\n]+"), " ")
            .trim()
            .take(26)
            .ifBlank { "$countryFa — $cityHint #${index + 1}" }

        return ServerNode(
            id = "${country}_${index}_${host.hashCode()}",
            countryCode = country,
            countryFa = countryFa,
            label = cleanName,
            flagEmoji = flag,
            protocol = protocol,
            host = host,
            port = port,
            rawConfig = line
        )
    }

    private fun detectTargetCountry(remark: String): String? {
        if (remark.isBlank()) return null
        val lower = remark.lowercase(Locale.ROOT)

        if (remark.contains("🇳🇱") ||
            lower.contains("netherlands") ||
            lower.contains("holland") ||
            lower.contains("amsterdam") ||
            lower.contains("هلند") ||
            Regex("(^|[^a-z])nl([^a-z]|$)").containsMatchIn(lower)
        ) return "NL"

        if (remark.contains("🇩🇪") ||
            lower.contains("germany") ||
            lower.contains("frankfurt") ||
            lower.contains("berlin") ||
            lower.contains("munich") ||
            lower.contains("nuremberg") ||
            lower.contains("falkenstein") ||
            lower.contains("آلمان") ||
            Regex("(^|[^a-z])de([^a-z]|$)").containsMatchIn(lower)
        ) return "DE"

        if (remark.contains("🇺🇸") ||
            lower.contains("united states") ||
            lower.contains("usa") ||
            lower.contains("america") ||
            lower.contains("new york") ||
            lower.contains("los angeles") ||
            lower.contains("dallas") ||
            lower.contains("ashburn") ||
            lower.contains("miami") ||
            lower.contains("seattle") ||
            lower.contains("آمریکا") ||
            Regex("(^|[^a-z])us([^a-z]|$)").containsMatchIn(lower)
        ) return "US"

        return null
    }

    private fun extractHostPort(configLine: String): Pair<String, Int>? {
        return try {
            val withoutFragment = configLine.substringBefore('#')
            val uri = URI(withoutFragment)
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            host to port
        } catch (_: Exception) {
            null
        }
    }
}
