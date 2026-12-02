package com.example.remotesupport

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.net.URL

object NetworkHelper {

    private const val PREFS_NAME = "remote_support_prefs"
    private const val KEY_DISCORD_WEBHOOK = "discord_webhook_url"
    private const val KEY_RELAY_URL = "relay_url"
    private const val FALLBACK_RELAY_URL = "https://remote-support-relay.onrender.com"

    fun getDefaultRelayUrl(): String =
        BuildConfig.DEFAULT_RELAY_URL.trim().trimEnd('/').ifEmpty { FALLBACK_RELAY_URL }

    fun getSavedWebhookUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DISCORD_WEBHOOK, null)?.trim()
        return if (saved.isNullOrEmpty()) BuildConfig.DEFAULT_DISCORD_WEBHOOK.trim() else saved
    }

    fun saveWebhookUrl(context: Context, url: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DISCORD_WEBHOOK, url.trim()).apply()
    }

    fun getSavedRelayUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_RELAY_URL, null)?.trim()?.trimEnd('/')
        return if (saved.isNullOrEmpty()) getDefaultRelayUrl() else saved
    }

    suspend fun warmUpRelay(rawUrl: String) = withContext(Dispatchers.IO) {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$trimmed/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 45000
                readTimeout = 45000
                setRequestProperty("User-Agent", "RemoteSupportAndroid/1.0")
            }
            connection.responseCode
        } catch (_: Exception) {
            // Best-effort cold-start wake-up
        } finally {
            connection?.disconnect()
        }
    }

    fun saveRelayUrl(context: Context, url: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_RELAY_URL, url.trim()).apply()
    }

    fun normalizeRelayWebSocketUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            trimmed.startsWith("wss://", ignoreCase = true) ||
                trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
            else -> "wss://$trimmed"
        }
        return try {
            val uri = URI(withScheme)
            if (uri.host.isNullOrBlank()) return null
            val cleanPath = (uri.rawPath ?: "").trimEnd('/')
            val finalPath = if (cleanPath.endsWith("/phone")) cleanPath else "$cleanPath/phone"
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            "${uri.scheme.lowercase()}://${uri.host}$portPart$finalPath"
        } catch (_: Exception) {
            null
        }
    }

    fun isValidDiscordWebhook(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("https://discord.com/api/webhooks/") ||
            trimmed.startsWith("https://discordapp.com/api/webhooks/") ||
            trimmed.startsWith("https://ptb.discord.com/api/webhooks/") ||
            trimmed.startsWith("https://canary.discord.com/api/webhooks/")
    }

    fun getLocalIpv4Addresses(): List<String> {
        val results = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { results.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever addresses were collected
        }
        return results.toList()
    }

    fun formatAddressUrls(addresses: List<String>, port: Int): String {
        if (addresses.isEmpty()) return "No active network IP detected"
        return addresses.joinToString("\n") { "http://$it:$port" }
    }

    suspend fun sendDiscordMessage(webhookUrl: String, message: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val trimmed = webhookUrl.trim()
            if (!isValidDiscordWebhook(trimmed)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Invalid Discord webhook URL (must start with https://discord.com/api/webhooks/)")
                )
            }

            var connection: HttpURLConnection? = null
            try {
                val url = URL(trimmed)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("User-Agent", "RemoteSupportAndroid/1.0")
                }

                val body = JSONObject().put("content", message).toString()
                connection.outputStream.use { os ->
                    os.write(body.toByteArray(Charsets.UTF_8))
                }

                val code = connection.responseCode
                if (code in 200..299) {
                    Result.success(Unit)
                } else {
                    Result.failure(IllegalStateException("Discord returned HTTP $code"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                connection?.disconnect()
            }
        }
}
