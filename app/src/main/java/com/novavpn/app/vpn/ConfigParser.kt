package com.novavpn.app.vpn

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

object ConfigParser {

    fun toXrayJson(rawUrl: String): String {
        val clean = rawUrl.trim()
        val outbound = when {
            clean.startsWith("vless://", ignoreCase = true) -> parseVlessOutbound(clean)
            clean.startsWith("trojan://", ignoreCase = true) -> parseTrojanOutbound(clean)
            clean.startsWith("ss://", ignoreCase = true) -> parseShadowsocksOutbound(clean)
            else -> throw IllegalArgumentException("پروتکل پشتیبانی نمی‌شود")
        }

        val root = JSONObject().apply {
            // Silent logging saves battery & disk I/O
            put("log", JSONObject().apply {
                put("loglevel", "none")
            })

            // Low-RAM connection policy
            put("policy", JSONObject().apply {
                put("levels", JSONObject().apply {
                    put("0", JSONObject().apply {
                        put("handshake", 4)
                        put("connIdle", 120)
                        put("uplinkOnly", 1)
                        put("downlinkOnly", 2)
                        put("bufferSize", 2) // 2 KB per connection -> ultra-low RAM
                    })
                })
            })

            put("dns", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put("1.1.1.1")
                    put("8.8.8.8")
                })
            })

            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("tag", "socks-in")
                    put("listen", "127.0.0.1")
                    put("port", 10808)
                    put("protocol", "socks")
                    put("settings", JSONObject().apply {
                        put("auth", "noauth")
                        put("udp", true)
                    })
                    put("sniffing", JSONObject().apply {
                        put("enabled", true)
                        put("destOverride", JSONArray().apply {
                            put("http")
                            put("tls")
                        })
                    })
                })
            })

            put("outbounds", JSONArray().apply {
                put(outbound)
                put(JSONObject().apply {
                    put("tag", "direct")
                    put("protocol", "freedom")
                })
                put(JSONObject().apply {
                    put("tag", "block")
                    put("protocol", "blackhole")
                })
            })

            // Bypass private/LAN IPs directly to save CPU & battery
            put("routing", JSONObject().apply {
                put("domainStrategy", "AsIs")
                put("rules", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "field")
                        put("ip", JSONArray().apply {
                            put("127.0.0.0/8")
                            put("10.0.0.0/8")
                            put("172.16.0.0/12")
                            put("192.168.0.0/16")
                        })
                        put("outboundTag", "direct")
                    })
                })
            })
        }

        return root.toString()
    }

    private fun parseVlessOutbound(url: String): JSONObject {
        val uri = URI(url.substringBefore('#'))
        val uuid = uri.userInfo ?: throw IllegalArgumentException("UUID یافت نشد")
        val host = uri.host ?: throw IllegalArgumentException("آدرس سرور یافت نشد")
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQuery(uri.rawQuery)

        val encryption = params["encryption"].orEmpty().ifBlank { "none" }
        val flow = params["flow"].orEmpty()

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vless")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", host)
                        put("port", port)
                        put("users", JSONArray().apply {
                            put(JSONObject().apply {
                                put("id", uuid)
                                put("encryption", encryption)
                                if (flow.isNotBlank()) put("flow", flow)
                            })
                        })
                    })
                })
            })
            put("streamSettings", buildStreamSettings(host, params))
        }
    }

    private fun parseTrojanOutbound(url: String): JSONObject {
        val uri = URI(url.substringBefore('#'))
        val password = uri.userInfo ?: throw IllegalArgumentException("رمز Trojan یافت نشد")
        val host = uri.host ?: throw IllegalArgumentException("آدرس سرور یافت نشد")
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQuery(uri.rawQuery).toMutableMap()
        if (!params.containsKey("security")) {
            params["security"] = "tls"
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "trojan")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", host)
                        put("port", port)
                        put("password", password)
                    })
                })
            })
            put("streamSettings", buildStreamSettings(host, params))
        }
    }

    private fun parseShadowsocksOutbound(url: String): JSONObject {
        val body = url.substringAfter("ss://").substringBefore('#')
        val method: String
        val password: String
        val host: String
        val port: Int

        if (body.contains("@")) {
            val userInfoRaw = body.substringBefore("@")
            val hostPort = body.substringAfter("@").substringBefore("?")
            val decodedUser = if (userInfoRaw.contains(":")) userInfoRaw else decodeBase64Safe(userInfoRaw)
            method = decodedUser.substringBefore(":")
            password = decodedUser.substringAfter(":")
            host = hostPort.substringBeforeLast(":")
            port = hostPort.substringAfterLast(":").toIntOrNull() ?: 443
        } else {
            val decoded = decodeBase64Safe(body)
            val userPart = decoded.substringBefore("@")
            val hostPort = decoded.substringAfter("@")
            method = userPart.substringBefore(":")
            password = userPart.substringAfter(":")
            host = hostPort.substringBeforeLast(":")
            port = hostPort.substringAfterLast(":").toIntOrNull() ?: 443
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "shadowsocks")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", host)
                        put("port", port)
                        put("method", method)
                        put("password", password)
                    })
                })
            })
        }
    }

    private fun buildStreamSettings(defaultHost: String, params: Map<String, String>): JSONObject {
        val network = params["type"].orEmpty().ifBlank { "tcp" }.lowercase()
        val security = params["security"].orEmpty().ifBlank { "none" }.lowercase()
        val sni = params["sni"].orEmpty().ifBlank { params["host"].orEmpty().ifBlank { defaultHost } }
        val fp = params["fp"].orEmpty().ifBlank { "chrome" }

        return JSONObject().apply {
            put("network", network)
            put("security", security)

            when (security) {
                "tls" -> {
                    put("tlsSettings", JSONObject().apply {
                        put("serverName", sni)
                        put("allowInsecure", true)
                        put("fingerprint", fp)
                        val alpn = params["alpn"].orEmpty()
                        if (alpn.isNotBlank()) {
                            put("alpn", JSONArray(alpn.split(",").map { it.trim() }))
                        }
                    })
                }
                "reality" -> {
                    put("realitySettings", JSONObject().apply {
                        put("serverName", sni)
                        put("fingerprint", fp)
                        put("publicKey", params["pbk"].orEmpty())
                        put("shortId", params["sid"].orEmpty())
                        put("spiderX", params["spx"].orEmpty().ifBlank { "/" })
                    })
                }
            }

            when (network) {
                "ws" -> {
                    val wsPath = params["path"].orEmpty().ifBlank { "/" }
                    val wsHost = params["host"].orEmpty().ifBlank { sni }
                    put("wsSettings", JSONObject().apply {
                        put("path", wsPath)
                        put("headers", JSONObject().apply {
                            put("Host", wsHost)
                        })
                    })
                }
                "grpc" -> {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", params["serviceName"].orEmpty())
                    })
                }
                "httpupgrade" -> {
                    val path = params["path"].orEmpty().ifBlank { "/" }
                    val hostHeader = params["host"].orEmpty().ifBlank { sni }
                    put("httpupgradeSettings", JSONObject().apply {
                        put("path", path)
                        put("host", hostHeader)
                    })
                }
            }
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        rawQuery.split("&").forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = decodeUrl(pair.substring(0, idx))
                val value = decodeUrl(pair.substring(idx + 1))
                map[key] = value
            }
        }
        return map
    }

    private fun decodeUrl(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Exception) {
            s
        }
    }

    private fun decodeBase64Safe(input: String): String {
        val padded = input.replace('-', '+').replace('_', '/')
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }
}
