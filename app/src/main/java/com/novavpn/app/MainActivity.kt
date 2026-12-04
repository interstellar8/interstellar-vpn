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
        val untaggedList = mutableListOf<ServerNode>()
        val seenHostPort = mutableSetOf<String>()

        for ((index, line) in collectedLines.withIndex()) {
            val parsed = parseConfigLine(line, index) ?: continue
            val uniqueKey = "${parsed.host}:${parsed.port}"
            if (!seenHostPort.add(uniqueKey)) continue

            when (parsed.countryCode) {
                "NL" -> if (nlList.size < MAX_PER_COUNTRY) nlList.add(parsed)
                "DE" -> if (deList.size < MAX_PER_COUNTRY) deList.add(parsed)
                "US" -> if (usList.size < MAX_PER_COUNTRY) usList.add(parsed)
                else -> if (untaggedList.size < MAX_PER_COUNTRY * 3) untaggedList.add(parsed)
            }

            if (nlList.size >= MAX_PER_COUNTRY &&
                deList.size >= MAX_PER_COUNTRY &&
                usList.size >= MAX_PER_COUNTRY
            ) {
                break
            }
        }

        // اگر منابع فعلی برچسب کشور نداشتند، از کانفیگ‌های سالم بدون برچسب استفاده کن
        val combined = mutableListOf<ServerNode>()
        combined.addAll(nlList)
        combined.addAll(deList)
        combined.addAll(usList)

        if (combined.size < 9 && untaggedList.isNotEmpty()) {
            val fallbackCountries = listOf(
                Triple("NL", "هلند", "🇳🇱"),
                Triple("DE", "آلمان", "🇩🇪"),
                Triple("US", "آمریکا", "🇺🇸")
            )
            var idx = 0
            for (node in untaggedList) {
                if (combined.size >= 18) break
                val (code, nameFa, flag) = fallbackCountries[idx % 3]
                idx++
                combined.add(
                    node.copy(
                        countryCode = code,
                        countryFa = nameFa,
                        flagEmoji = flag,
                        label = "سرور عمومی #$idx"
                    )
                )
            }
        }

        if (combined.isEmpty()) {
            return@withContext FetchResult(
                servers = emptyList(),
                sourceCount = successfulSources,
                errorMessage = "هیچ کانفیگ قابل استفاده‌ای در این لینک‌ها وجود نداشت."
            )
        }

        FetchResult(servers = combined, sourceCount = successfulSources)
    }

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
                setRequestProperty("User-Agent", "NovaVPN/4.1 (Android)")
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

        val (host, port) = extractHostPort(line) ?: return null

        val hashIdx = line.indexOf('#')
        val rawRemark = if (hashIdx != -1) line.substring(hashIdx + 1) else ""
        val decodedRemark = try {
            URLDecoder.decode(rawRemark, "UTF-8")
        } catch (_: Exception) {
            rawRemark
        }

        val country = detectTargetCountry(decodedRemark) ?: "ANY"
        val countryFa = when (country) {
            "NL" -> "هلند"
            "DE" -> "آلمان"
            "US" -> "آمریکا"
            else -> "عمومی"
        }
        val flag = when (country) {
            "NL" -> "🇳🇱"
            "DE" -> "🇩🇪"
            "US" -> "🇺🇸"
            else -> "🌍"
        }

        val cleanName = decodedRemark
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .take(26)
            .ifBlank { "$countryFa #${index + 1}" }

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
            lower.contains(" nl ") ||
            lower.startsWith("nl-") ||
            lower.contains("-nl-")
        ) return "NL"

        if (remark.contains("🇩🇪") ||
            lower.contains("germany") ||
            lower.contains("frankfurt") ||
            lower.contains("berlin") ||
            lower.contains("munich") ||
            lower.contains("nuremberg") ||
            lower.contains("falkenstein") ||
            lower.contains("آلمان") ||
            lower.contains(" de ") ||
            lower.startsWith("de-") ||
            lower.contains("-de-")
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
            lower.contains(" us ") ||
            lower.startsWith("us-") ||
            lower.contains("-us-")
        ) return "US"

        return null
    }

    private fun extractHostPort(configLine: String): Pair<String, Int>? {
        return try {
            val body = configLine
                .substringAfter("://")
                .substringBefore('#')
                .substringBefore('?')
                .substringBefore('/')

            val hostPort = if (body.contains('@')) {
                body.substringAfter('@')
            } else {
                // Shadowsocks base64 without @
                val decoded = decodeIfBase64(body)
                if (decoded.contains('@')) decoded.substringAfter('@') else return null
            }

            if (hostPort.isBlank()) return null

            if (hostPort.startsWith("[")) {
                val closeIdx = hostPort.indexOf(']')
                if (closeIdx <= 1) return null
                val host = hostPort.substring(1, closeIdx)
                val portStr = hostPort.substring(closeIdx + 1).removePrefix(":")
                val port = portStr.toIntOrNull() ?: 443
                return host to port
            }

            val colonIdx = hostPort.lastIndexOf(':')
            val host = if (colonIdx > 0) hostPort.substring(0, colonIdx) else hostPort
            val port = if (colonIdx > 0) hostPort.substring(colonIdx + 1).toIntOrNull() ?: 443 else 443
            if (host.isBlank() || host.contains(' ')) return null
            host to port
        } catch (_: Exception) {
            null
        }
    }
}
