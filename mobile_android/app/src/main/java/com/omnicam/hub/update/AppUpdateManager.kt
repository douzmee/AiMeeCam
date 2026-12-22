package com.omnicam.hub.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.omnicam.hub.BuildConfig
import com.omnicam.hub.protocol.OmniCamJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

@Serializable
data class AppVersionInfo(
    val hubVersion: String = "1.0.0",
    val versionCode: Int = 0,
    val versionName: String = "",
    val apkAvailable: Boolean = false,
    val apkSize: Long = 0L,
    val apkFilename: String = "omnicam-update.apk",
    val changelog: String = ""
) {
    fun isNewerThanInstalled(): Boolean {
        return apkAvailable && versionCode > BuildConfig.VERSION_CODE
    }
}

/**
 * Built-in LAN / USB OTA APK Updater for OmniCam Android.
 *
 * Queries `GET /api/app/version` from the connected PC Hub, downloads `GET /api/app/download`
 * with live progress callbacks into app cache, and launches Android's package installer via
 * FileProvider (no `adb` required for future updates).
 */
class AppUpdateManager(private val context: Context) {

    companion object {
        private const val TAG = "OmniCam.OTAUpdate"
        private const val APK_MIME = "application/vnd.android.package-archive"
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var pendingInstallApk: File? = null
        private set

    suspend fun checkForUpdate(httpBaseUrl: String): Result<AppVersionInfo> = withContext(Dispatchers.IO) {
        try {
            val base = httpBaseUrl.trimEnd('/')
            val req = Request.Builder()
                .url("$base/api/app/version")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${resp.code} from /api/app/version"))
                }
                val body = resp.body?.string()
                    ?: return@withContext Result.failure(IllegalStateException("Empty version response"))
                val parsed = OmniCamJson.instance.decodeFromString<AppVersionInfo>(body)
                Result.success(parsed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "OTA version check failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun downloadApk(
        httpBaseUrl: String,
        versionInfo: AppVersionInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val base = httpBaseUrl.trimEnd('/')
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Clean previous cached APKs so storage never grows
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile && old.name.endsWith(".apk")) {
                    try {
                        old.delete()
                    } catch (_: Exception) {
                    }
                }
            }
            val safeName = "omnicam-v${versionInfo.versionName}-b${versionInfo.versionCode}.apk"
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val targetFile = File(updatesDir, safeName)

            val req = Request.Builder()
                .url("$base/api/app/download")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("APK download failed (HTTP ${resp.code})"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty APK body"))
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: versionInfo.apkSize
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                withContext(Dispatchers.Main) {
                                    onProgress(pct, downloaded, totalBytes)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (targetFile.length() <= 0L) {
                    return@withContext Result.failure(IllegalStateException("Downloaded APK is empty"))
                }
                withContext(Dispatchers.Main) {
                    onProgress(100, downloaded, totalBytes.coerceAtLeast(downloaded))
                }
                Result.success(targetFile)
            }
        } catch (e: Exception) {
            Log.e(TAG, "OTA APK download failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Launches Android's system Package Installer via FileProvider.
     * On Android 8+ (API 26+), prompts the user to allow "Install unknown apps" first if not yet granted.
     */
    fun launchInstaller(activity: Activity, apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            Toast.makeText(activity, "Downloaded APK file is missing.", Toast.LENGTH_LONG).show()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            Toast.makeText(
                activity,
                "Allow 'Install unknown apps' for OmniCam, then return to complete the update.",
                Toast.LENGTH_LONG
            ).show()
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(permIntent)
            return false
        }

        pendingInstallApk = null
        return try {
            val contentUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch APK installer: ${e.message}", e)
            Toast.makeText(activity, "Unable to launch installer: ${e.message}", Toast.LENGTH_LONG).show()
            false
        }
    }

    fun consumePendingInstallIfPermitted(activity: Activity) {
        val apk = pendingInstallApk ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            launchInstaller(activity, apk)
        }
    }
}
