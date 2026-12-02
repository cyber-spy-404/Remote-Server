package com.example.remotesupport

import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.net.URL
import java.util.UUID

object NetworkHelper {

    private const val PREFS_NAME = "remote_support_prefs"
    private const val KEY_DISCORD_WEBHOOK = "discord_webhook_url"
    private const val KEY_RELAY_URL = "relay_url"
    private const val KEY_DEVICE_ID = "device_uid"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_ALWAYS_ON_FILES = "always_on_files"
    private const val FALLBACK_RELAY_URL = "https://remote-support-relay.onrender.com"

    fun isAlwaysOnFilesEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ALWAYS_ON_FILES, true)
    }

    fun setAlwaysOnFilesEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ALWAYS_ON_FILES, enabled).apply()
    }

    fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing

        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        }?.trim().orEmpty()

        val generated = if (androidId.length >= 6 && androidId != "9774d56d682e549c") {
            "dev-${androidId.take(12).lowercase()}"
        } else {
            "dev-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        }
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun getDefaultDeviceName(context: Context): String {
        val suffix = getOrCreateDeviceId(context).takeLast(4)
        val rawModel = (Build.MODEL ?: "Android").trim()
        val cleanModel = rawModel
            .replace(Regex("[^A-Za-z0-9_-]+"), "-")
            .trim('-')
            .ifEmpty { "Android" }
            .take(24)
        return "$cleanModel-$suffix"
    }

    fun getSavedDeviceName(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        val generated = getDefaultDeviceName(context)
        prefs.edit().putString(KEY_DEVICE_NAME, generated).apply()
        return generated
    }

    fun saveDeviceName(context: Context, name: String): String {
        val clean = name.trim().replace(Regex("\\s+"), " ").take(48)
        val finalName = if (clean.isEmpty()) getDefaultDeviceName(context) else clean
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DEVICE_NAME, finalName).apply()
        return finalName
    }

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
