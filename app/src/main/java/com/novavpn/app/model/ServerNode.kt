package com.novavpn.app.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class CountryFilter(
    val code: String,
    val titleFa: String,
    val flagEmoji: String
) {
    ALL("ALL", "همه", "🌍"),
    NL("NL", "هلند", "🇳🇱"),
    DE("DE", "آلمان", "🇩🇪"),
    US("US", "آمریکا", "🇺🇸")
}

data class ServerNode(
    val id: String,
    val countryCode: String, // "NL", "DE", "US"
    val countryFa: String,
    val label: String,
    val flagEmoji: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val rawConfig: String,
    val pingMs: Int = -1 // -1 = not tested, -2 = timeout
)

object ServerRepository {
    private const val PREFS_NAME = "novavpn_v3_prefs"
    private const val KEY_SERVERS_JSON = "cached_servers_json"
    private const val KEY_SUB_URLS = "github_sub_urls"

    val defaultSubscriptionUrls = listOf(
        "https://raw.githubusercontent.com/barry-far/V2ray-Configs/main/Splitted-By-Protocol/vless.txt",
        "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/vless",
        "https://raw.githubusercontent.com/MahsaNetConfigTopic/config/main/xray_final.txt"
    )

    val fallbackServers = listOf(
        ServerNode(
            id = "fallback_nl",
            countryCode = "NL",
            countryFa = "هلند",
            label = "هلند — آمستردام (برای آپدیت ↻ را بزنید)",
            flagEmoji = "🇳🇱",
            protocol = "VLESS",
            host = "nl.example.workers.dev",
            port = 443,
            rawConfig = "vless://00000000-0000-0000-0000-000000000000@nl.example.workers.dev:443?encryption=none&security=tls&type=ws#Netherlands"
        ),
        ServerNode(
            id = "fallback_de",
            countryCode = "DE",
            countryFa = "آلمان",
            label = "آلمان — فرانکفورت (برای آپدیت ↻ را بزنید)",
            flagEmoji = "🇩🇪",
            protocol = "VLESS",
            host = "de.example.workers.dev",
            port = 443,
            rawConfig = "vless://00000000-0000-0000-0000-000000000000@de.example.workers.dev:443?encryption=none&security=tls&type=ws#Germany"
        ),
        ServerNode(
            id = "fallback_us",
            countryCode = "US",
            countryFa = "آمریکا",
            label = "آمریکا — نیویورک (برای آپدیت ↻ را بزنید)",
            flagEmoji = "🇺🇸",
            protocol = "VLESS",
            host = "us.example.workers.dev",
            port = 443,
            rawConfig = "vless://00000000-0000-0000-0000-000000000000@us.example.workers.dev:443?encryption=none&security=tls&type=ws#USA"
        )
    )

    fun getSubscriptionUrls(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SUB_URLS, null) ?: return defaultSubscriptionUrls
        return saved.lines().map { it.trim() }.filter { it.startsWith("http") }
            .ifEmpty { defaultSubscriptionUrls }
    }

    fun saveSubscriptionUrls(context: Context, urlsText: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SUB_URLS, urlsText.trim()).apply()
    }

    fun loadCachedServers(context: Context): List<ServerNode> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val jsonStr = prefs.getString(KEY_SERVERS_JSON, null) ?: return fallbackServers
        return try {
            val arr = JSONArray(jsonStr)
            val list = mutableListOf<ServerNode>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ServerNode(
                        id = obj.getString("id"),
                        countryCode = obj.getString("countryCode"),
                        countryFa = obj.getString("countryFa"),
                        label = obj.getString("label"),
                        flagEmoji = obj.getString("flagEmoji"),
                        protocol = obj.getString("protocol"),
                        host = obj.getString("host"),
                        port = obj.getInt("port"),
                        rawConfig = obj.getString("rawConfig"),
                        pingMs = obj.optInt("pingMs", -1)
                    )
                )
            }
            list.ifEmpty { fallbackServers }
        } catch (_: Exception) {
            fallbackServers
        }
    }

    fun saveCachedServers(context: Context, servers: List<ServerNode>) {
        val arr = JSONArray()
        servers.forEach { s ->
            val obj = JSONObject().apply {
                put("id", s.id)
                put("countryCode", s.countryCode)
                put("countryFa", s.countryFa)
                put("label", s.label)
                put("flagEmoji", s.flagEmoji)
                put("protocol", s.protocol)
                put("host", s.host)
                put("port", s.port)
                put("rawConfig", s.rawConfig)
                put("pingMs", s.pingMs)
            }
            arr.put(obj)
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SERVERS_JSON, arr.toString()).apply()
    }
}
