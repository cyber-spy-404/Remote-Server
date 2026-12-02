package com.example.remotesupport

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class FileOpResult(
    val statusCode: Int,
    val jsonBody: String? = null,
    val bytes: ByteArray? = null,
    val file: File? = null,
    val fileName: String? = null
)

object FileManagerHelper {

    private const val MAX_RELAY_READ_BYTES = 10 * 1024 * 1024 // 10 MB
    private const val INSTALL_CHANNEL_ID = "remote_support_install_channel"
    private const val INSTALL_NOTIFICATION_ID = 2001

    fun hasStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun storageRoot(): File = Environment.getExternalStorageDirectory().canonicalFile

    private fun resolveSafePath(rawPath: String?): File {
        val root = storageRoot()
        val rel = (rawPath ?: "").trim().replace('\\', '/')
        if (rel.contains('\u0000')) {
            throw SecurityException("Invalid path")
        }
        val clean = rel.trimStart('/')
        val candidate = if (clean.isEmpty()) root else File(root, clean).canonicalFile
        val rootPath = root.path
        if (candidate != root && !candidate.path.startsWith(rootPath + File.separator)) {
            throw SecurityException("Path outside storage root is forbidden")
        }
        return candidate
    }

    private fun relativeOf(file: File, root: File): String {
        if (file == root) return ""
        return file.path.removePrefix(root.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    fun list(rawPath: String?): FileOpResult {
        return try {
            val root = storageRoot()
            val dir = resolveSafePath(rawPath)
            if (!dir.exists()) {
                return FileOpResult(404, errorJson("Directory not found"))
            }
            if (!dir.isDirectory) {
                return FileOpResult(400, errorJson("Path is not a directory"))
            }
            val children = dir.listFiles()
                ?: return FileOpResult(403, errorJson("Cannot list directory (grant All Files Access on phone)"))

            val sorted = children.sortedWith(
                compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
            )
            val entries = JSONArray()
            for (child in sorted) {
                entries.put(
                    JSONObject()
                        .put("name", child.name)
                        .put("path", relativeOf(child, root))
                        .put("isDir", child.isDirectory)
                        .put("size", if (child.isFile) child.length() else 0L)
                        .put("modifiedMs", child.lastModified())
                )
            }
            val body = JSONObject()
                .put("ok", true)
                .put("path", relativeOf(dir, root))
                .put("entries", entries)
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Failed to list directory"))
        }
    }

    fun search(rawPath: String?, rawQuery: String?): FileOpResult {
        return try {
            val query = (rawQuery ?: "").trim().lowercase()
            if (query.isEmpty()) {
                return FileOpResult(400, errorJson("Search query is required"))
            }
            val root = storageRoot()
            val startDir = resolveSafePath(rawPath)
            if (!startDir.exists() || !startDir.isDirectory) {
                return FileOpResult(404, errorJson("Search directory not found"))
            }

            val baseRel = relativeOf(startDir, root)
            val entries = JSONArray()
            val queue = ArrayDeque<Pair<File, Int>>()
            queue.add(startDir to 0)

            val maxResults = 200
            val maxDepth = 12
            val deadlineMs = System.currentTimeMillis() + 6000L
            var truncated = false

            while (queue.isNotEmpty()) {
                if (System.currentTimeMillis() > deadlineMs || entries.length() >= maxResults) {
                    truncated = true
                    break
                }
                val (dir, depth) = queue.removeFirst()
                val children = dir.listFiles() ?: continue
                for (child in children) {
                    val rel = relativeOf(child, root)
                    val displayName = if (baseRel.isNotEmpty() && rel.startsWith("$baseRel/")) {
                        rel.removePrefix("$baseRel/")
                    } else {
                        rel.ifEmpty { child.name }
                    }
                    if (displayName.lowercase().contains(query)) {
                        entries.put(
                            JSONObject()
                                .put("name", displayName)
                                .put("path", rel)
                                .put("isDir", child.isDirectory)
                                .put("size", if (child.isFile) child.length() else 0L)
                                .put("modifiedMs", child.lastModified())
                        )
                        if (entries.length() >= maxResults) {
                            truncated = true
                            break
                        }
                    }
                    if (child.isDirectory && depth < maxDepth) {
                        queue.addLast(child to (depth + 1))
                    }
                }
            }

            val body = JSONObject()
                .put("ok", true)
                .put("path", baseRel)
                .put("query", rawQuery?.trim() ?: "")
                .put("truncated", truncated)
                .put("entries", entries)
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Search failed"))
        }
    }

    fun read(rawPath: String?, forRelay: Boolean = false): FileOpResult {
        return try {
            val target = resolveSafePath(rawPath)
            if (!target.exists() || !target.isFile) {
                return FileOpResult(404, errorJson("File not found"))
            }
            if (!target.canRead()) {
                return FileOpResult(403, errorJson("File is not readable"))
            }
            if (forRelay) {
                if (target.length() > MAX_RELAY_READ_BYTES) {
                    return FileOpResult(413, errorJson("File exceeds 10 MB relay limit; use direct LAN port 8081 for larger files"))
                }
                return FileOpResult(200, bytes = target.readBytes(), fileName = target.name)
            }
            FileOpResult(200, file = target, fileName = target.name)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Failed to read file"))
        }
    }

    fun write(rawPath: String?, contentBytes: ByteArray): FileOpResult {
        return try {
            val root = storageRoot()
            val target = resolveSafePath(rawPath)
            if (target == root) {
                return FileOpResult(403, errorJson("Cannot overwrite storage root"))
            }
            if (target.isDirectory) {
                return FileOpResult(400, errorJson("Target path is a directory"))
            }
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    return FileOpResult(500, errorJson("Failed to create parent directory"))
                }
            }
            target.writeBytes(contentBytes)
            val body = JSONObject()
                .put("ok", true)
                .put("path", relativeOf(target, root))
                .put("size", target.length())
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Failed to write file"))
        }
    }

    fun mkdir(rawPath: String?): FileOpResult {
        return try {
            val root = storageRoot()
            val target = resolveSafePath(rawPath)
            if (target == root) {
                return FileOpResult(400, errorJson("Root already exists"))
            }
            if (target.exists()) {
                return if (target.isDirectory) {
                    FileOpResult(200, JSONObject().put("ok", true).put("path", relativeOf(target, root)).toString())
                } else {
                    FileOpResult(409, errorJson("A file with that name already exists"))
                }
            }
            if (!target.mkdirs()) {
                return FileOpResult(500, errorJson("Failed to create folder"))
            }
            FileOpResult(200, JSONObject().put("ok", true).put("path", relativeOf(target, root)).toString())
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Failed to create folder"))
        }
    }

    fun rename(rawFrom: String?, rawTo: String?): FileOpResult {
        return try {
            val root = storageRoot()
            val src = resolveSafePath(rawFrom)
            val dst = resolveSafePath(rawTo)
            if (src == root || dst == root) {
                return FileOpResult(403, errorJson("Cannot rename storage root"))
            }
            if (!src.exists()) {
                return FileOpResult(404, errorJson("Source does not exist"))
            }
            if (dst.exists()) {
                return FileOpResult(409, errorJson("Destination already exists"))
            }
            dst.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    return FileOpResult(500, errorJson("Failed to create destination folder"))
                }
            }
            if (!src.renameTo(dst)) {
                return FileOpResult(500, errorJson("Rename failed"))
            }
            val body = JSONObject()
                .put("ok", true)
                .put("from", relativeOf(src, root))
                .put("to", relativeOf(dst, root))
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Rename failed"))
        }
    }

    fun delete(rawPath: String?): FileOpResult {
        return try {
            val root = storageRoot()
            val target = resolveSafePath(rawPath)
            if (target == root) {
                return FileOpResult(403, errorJson("Cannot delete storage root"))
            }
            if (!target.exists()) {
                return FileOpResult(404, errorJson("Target not found"))
            }
            if (!target.deleteRecursively()) {
                return FileOpResult(500, errorJson("Delete failed"))
            }
            val body = JSONObject()
                .put("ok", true)
                .put("path", relativeOf(target, root))
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Delete failed"))
        }
    }

    fun installApk(context: Context, rawPath: String?): FileOpResult {
        return try {
            val root = storageRoot()
            val target = resolveSafePath(rawPath)
            if (!target.exists() || !target.isFile) {
                return FileOpResult(404, errorJson("APK file not found"))
            }
            if (!target.name.lowercase().endsWith(".apk")) {
                return FileOpResult(400, errorJson("Only .apk files can be installed"))
            }
            if (!target.canRead()) {
                return FileOpResult(403, errorJson("APK file is not readable"))
            }
            if (!context.packageManager.canRequestPackageInstalls()) {
                return FileOpResult(
                    403,
                    errorJson("Enable 'Allow from this source' (App Install Permission) on the phone first")
                )
            }

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                target
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val launchedViaAccessibility = UiAutomationService.launchActivityFromAccessibility(installIntent)
            if (!launchedViaAccessibility) {
                try {
                    context.startActivity(installIntent)
                } catch (_: Exception) {
                    // Android 10+ may block background starts without Accessibility; notification fallback covers it
                }
                postInstallNotification(context, target.name, installIntent)
            }

            val body = JSONObject()
                .put("ok", true)
                .put("path", relativeOf(target, root))
                .put("fileName", target.name)
                .put("mode", if (launchedViaAccessibility) "activity" else "notification")
                .put(
                    "message",
                    if (launchedViaAccessibility) {
                        "Installer opened on phone screen for ${target.name}"
                    } else {
                        "Install prompt posted on phone for ${target.name} (tap Screen viewer or notification to confirm)"
                    }
                )
                .toString()
            FileOpResult(200, jsonBody = body)
        } catch (e: SecurityException) {
            FileOpResult(403, errorJson(e.message ?: "Forbidden"))
        } catch (e: Exception) {
            FileOpResult(500, errorJson(e.message ?: "Failed to open APK installer"))
        }
    }

    private fun postInstallNotification(context: Context, fileName: String, installIntent: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            INSTALL_CHANNEL_ID,
            "Remote APK Install Prompts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications to confirm remote APK installation"
        }
        manager.createNotificationChannel(channel)

        val pendingIntent = PendingIntent.getActivity(
            context,
            INSTALL_NOTIFICATION_ID,
            installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, INSTALL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentTitle("Install APK: $fileName")
            .setContentText("Tap to open Android App Installer")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        manager.notify(INSTALL_NOTIFICATION_ID, notification)
    }

    fun handleRelayRpc(req: JSONObject, filesEnabled: Boolean, context: Context): String {
        val id = req.optString("id", "")
        if (!filesEnabled) {
            return JSONObject()
                .put("type", "fs_res")
                .put("id", id)
                .put("status", 403)
                .put("bodyJson", errorJson("Remote file access is disabled on the phone"))
                .toString()
        }

        val op = req.optString("op", "")
        val result = when (op) {
            "list" -> list(req.optString("path", ""))
            "search" -> search(req.optString("path", ""), req.optString("q", ""))
            "read" -> read(req.optString("path", ""), forRelay = true)
            "write" -> {
                val b64 = req.optString("dataBase64", "")
                val bytes = if (b64.isNotEmpty()) {
                    Base64.decode(b64, Base64.DEFAULT)
                } else {
                    req.optString("text", "").toByteArray(Charsets.UTF_8)
                }
                write(req.optString("path", ""), bytes)
            }
            "mkdir" -> mkdir(req.optString("path", ""))
            "rename" -> rename(req.optString("from", ""), req.optString("to", ""))
            "delete" -> delete(req.optString("path", ""))
            "install" -> installApk(context, req.optString("path", ""))
            else -> FileOpResult(400, errorJson("Unknown file operation"))
        }

        val res = JSONObject()
            .put("type", "fs_res")
            .put("id", id)
            .put("status", result.statusCode)
        result.jsonBody?.let { res.put("bodyJson", it) }
        result.bytes?.let { res.put("dataBase64", Base64.encodeToString(it, Base64.NO_WRAP)) }
        result.fileName?.let { res.put("fileName", it) }
        return res.toString()
    }
}
