package com.mobilerun.portal.update

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.api.ApiHandler
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class UpdateInfo(
    val latestVersion: String,
    val versionCode: Long,
    val packageName: String,
    val apkUrl: String,
    val checksum: String,
)

sealed class UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult()
    object UpToDate : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

sealed class InstallResult {
    data class Done(val success: Boolean, val message: String) : InstallResult()
    data class SignatureConflict(
        val apkSavedToDownloads: Boolean,
        val apkUrl: String?,
    ) : InstallResult()
}

class UpdateException(message: String) : IOException(message)

object UpdateChecker {
    private const val TAG = "GenAgent/Update"
    private const val USER_AGENT = "GenAgent-AutoUpdater/1.0"
    private const val PREFS_NAME = "portal_update"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_CACHED_VERSION = "cached_version"
    private const val KEY_CACHED_VERSION_CODE = "cached_version_code"
    private const val KEY_CACHED_PACKAGE_NAME = "cached_package_name"
    private const val KEY_CACHED_APK_URL = "cached_apk_url"
    private const val KEY_CACHED_CHECKSUM = "cached_checksum"
    private const val KEY_RELAUNCH_REQUESTED_MS = "relaunch_requested_ms"
    private const val RELAUNCH_REQUEST_TTL_MS = 10 * 60 * 1000L
    private const val STAGING = "/data/local/tmp/genagent-update.apk"
    const val APK_CACHE_FILENAME = "portal-update.apk"

    private val checkIntervalMs: Long
        get() = BuildConfig.UPDATE_INTERVAL_MINUTES * 60_000L

    @Volatile
    var pendingInstallResult: InstallResult? = null

    @Volatile
    var pendingInstallApkUrl: String? = null

    private val updateInstallInProgress = AtomicBoolean(false)
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val apiClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val downloadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .followRedirects(true)
            .build()
    }

    fun checkOnStartupIfNeeded(
        context: Context,
        callback: (UpdateCheckResult) -> Unit,
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val recentlyChecked =
            System.currentTimeMillis() - prefs.getLong(KEY_LAST_CHECK_MS, 0L) < checkIntervalMs
        if (recentlyChecked) {
            val cached = getCachedUpdate(context)
            callback(if (cached != null) UpdateCheckResult.Available(cached) else UpdateCheckResult.UpToDate)
            return
        }
        checkForUpdate(context, callback)
    }

    fun checkForUpdate(
        context: Context,
        callback: (UpdateCheckResult) -> Unit,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val result = try {
                val info = checkBlocking(appContext)
                if (info != null) UpdateCheckResult.Available(info) else UpdateCheckResult.UpToDate
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.message}")
                UpdateCheckResult.Failed(e.message ?: "Update check failed")
            }
            mainHandler.post { callback(result) }
        }
    }

    fun checkBlocking(context: Context): UpdateInfo? {
        val request = Request.Builder()
            .url(BuildConfig.UPDATE_API)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        val info = apiClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw UpdateException("Check failed: HTTP ${response.code}")
            }
            val body = response.body?.string()
            if (body.isNullOrBlank()) throw UpdateException("Empty response")
            try {
                parseFeed(body, context.packageName)
            } catch (e: IllegalArgumentException) {
                throw UpdateException(e.message ?: "Invalid update response")
            }
        }
        markChecked(context)
        return if (info.versionCode > getInstalledVersionCode(context)) {
            cacheUpdate(context, info)
            info
        } else {
            clearCachedUpdate(context)
            null
        }
    }

    fun getCachedUpdate(context: Context): UpdateInfo? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val info = UpdateInfo(
            latestVersion = prefs.getString(KEY_CACHED_VERSION, null) ?: return null,
            versionCode = prefs.getLong(KEY_CACHED_VERSION_CODE, -1L),
            packageName = prefs.getString(KEY_CACHED_PACKAGE_NAME, null) ?: return null,
            apkUrl = prefs.getString(KEY_CACHED_APK_URL, null) ?: return null,
            checksum = prefs.getString(KEY_CACHED_CHECKSUM, null) ?: "",
        )
        return if (info.versionCode > getInstalledVersionCode(context)) info else null
    }

    fun downloadAndInstall(
        context: Context,
        updateInfo: UpdateInfo,
        onProgress: (Int) -> Unit,
        onError: (String) -> Unit,
    ) {
        val appContext = context.applicationContext
        if (updateInstallInProgress.get()) return
        executor.execute {
            try {
                requestRelaunchAfterUpdate(appContext)
                installBlocking(appContext, updateInfo) { percent ->
                    mainHandler.post { onProgress(percent) }
                }
            } catch (e: Exception) {
                clearRelaunchAfterUpdate(appContext)
                val message = "Update failed: ${e.message}"
                if (pendingInstallResult !is InstallResult.SignatureConflict) {
                    pendingInstallResult = InstallResult.Done(false, message)
                }
                mainHandler.post { onError(message) }
            }
        }
    }

    fun installBlocking(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit = {},
    ) {
        if (!updateInstallInProgress.compareAndSet(false, true)) {
            throw UpdateException("An update is already being installed")
        }
        pendingInstallApkUrl = info.apkUrl
        val apkFile = File(context.cacheDir, APK_CACHE_FILENAME)
        try {
            if (!RootShell.isRooted()) {
                throw UpdateException("Root access is required to install an update")
            }
            download(info.apkUrl, apkFile, onProgress)

            if (info.checksum.isNotEmpty() && !matchesChecksum(apkFile, info.checksum)) {
                apkFile.delete()
                throw UpdateException("Downloaded APK failed checksum verification")
            }

            val archivePackageName = getArchivePackageName(context, apkFile)
            if (archivePackageName != context.packageName) {
                apkFile.delete()
                throw UpdateException(
                    if (archivePackageName == null) {
                        "Downloaded file is not a valid APK"
                    } else {
                        "Update is for $archivePackageName, not ${context.packageName}"
                    },
                )
            }

            val staged = RootShell.exec(
                "cat ${RootShell.quote(apkFile.absolutePath)} > $STAGING && chmod 644 $STAGING",
            )
            if (!staged.isSuccess) {
                throw UpdateException("Could not stage the update: ${staged.stderr.trim()}")
            }

            Log.i(TAG, "installing ${info.versionCode} over ${getInstalledVersionCode(context)}")
            val result = RootShell.exec("pm install -r $STAGING")
            RootShell.exec("rm -f $STAGING")

            val output = (result.stdout + result.stderr).trim()
            if (!output.contains("Success", ignoreCase = true)) {
                if (output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true)) {
                    pendingInstallResult = InstallResult.SignatureConflict(
                        saveCachedApkToDownloads(context) != null,
                        info.apkUrl,
                    )
                    context.sendBroadcast(
                        Intent(UpdateInstallReceiver.ACTION_SIGNATURE_CONFLICT)
                            .setPackage(context.packageName)
                            .putExtra(UpdateInstallReceiver.EXTRA_APK_URL, info.apkUrl),
                    )
                }
                throw UpdateException(output.ifEmpty { "pm install failed (exit ${result.exitCode})" })
            }
            apkFile.delete()
            clearCachedUpdate(context)
            pendingInstallResult = InstallResult.Done(true, "Update installed successfully")
            broadcastResult(context, true, "Update installed successfully")
            Log.i(TAG, "installed update ${info.versionCode}")
        } finally {
            pendingInstallApkUrl = null
            clearActiveInstallState()
        }
    }

    fun isUpdateInstallInProgress(): Boolean = updateInstallInProgress.get()

    fun clearActiveInstallState() {
        updateInstallInProgress.set(false)
    }

    fun requestRelaunchAfterUpdate(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_RELAUNCH_REQUESTED_MS, System.currentTimeMillis())
            .commit()
    }

    fun clearRelaunchAfterUpdate(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RELAUNCH_REQUESTED_MS)
            .apply()
    }

    fun consumeRelaunchAfterUpdate(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val requestedAt = prefs.getLong(KEY_RELAUNCH_REQUESTED_MS, 0L)
        if (requestedAt == 0L) return false

        prefs.edit().remove(KEY_RELAUNCH_REQUESTED_MS).apply()
        val ageMs = System.currentTimeMillis() - requestedAt
        return ageMs in 0..RELAUNCH_REQUEST_TTL_MS
    }

    fun parseFeed(rawJson: String, expectedPackageName: String): UpdateInfo {
        val data = JSONObject(rawJson).optJSONObject("data")
        requireNotNull(data) { "Update response missing data field" }

        val versionCode = data.optString("version_code").trim().toLongOrNull()
        require(versionCode != null && versionCode > 0) { "Update response has no usable version_code" }

        val apkUrl = data.optString("download_link").trim()
        require(apkUrl.isNotBlank()) { "Update response has no download_link" }

        val checksum = data.optString("checksum").trim().lowercase(Locale.US)
        require(checksum.isEmpty() || checksum.matches(Regex("^([0-9a-f]{40}|[0-9a-f]{64})$"))) {
            "Update response has an invalid checksum"
        }

        val version = data.optString("version_name").trim().removePrefix("v")
            .ifEmpty { data.optString("version").trim().removePrefix("v") }
            .ifEmpty { versionCode.toString() }

        return UpdateInfo(version, versionCode, expectedPackageName, apkUrl, checksum)
    }

    fun isNewerVersion(latest: String, current: String): Boolean {
        val latestParts = latest.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val currentParts = current.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val latestPart = latestParts.getOrElse(i) { 0 }
            val currentPart = currentParts.getOrElse(i) { 0 }
            if (latestPart > currentPart) return true
            if (latestPart < currentPart) return false
        }
        return false
    }

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256Hex(file: File): String = digestFile(file, "SHA-256")

    fun matchesSha256(file: File, expectedSha256: String): Boolean {
        return sha256Hex(file).equals(expectedSha256, ignoreCase = true)
    }

    fun matchesChecksum(file: File, expected: String): Boolean {
        val algorithm = if (expected.length == 40) "SHA-1" else "SHA-256"
        return digestFile(file, algorithm).equals(expected, ignoreCase = true)
    }

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun saveCachedApkToDownloads(context: Context): Uri? {
        val cacheFile = File(context.cacheDir, APK_CACHE_FILENAME)
        if (!cacheFile.exists()) return null

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "GenAgent-update.apk")
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val written = resolver.openOutputStream(uri)?.use { output ->
                    cacheFile.inputStream().use { input -> input.copyTo(output) }
                    true
                } ?: false
                if (!written) {
                    resolver.delete(uri, null, null)
                    return null
                }
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
                uri
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir =
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                downloadsDir.mkdirs()
                val output = File(downloadsDir, "GenAgent-update.apk")
                cacheFile.copyTo(output, overwrite = true)
                Uri.fromFile(output)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save cached APK to Downloads", e)
            null
        }
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UpdateException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw UpdateException("Empty download response")
            val total = body.contentLength()
            var written = 0L
            var lastProgress = -1
            target.outputStream().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0) {
                            val progress = (written * 100 / total).toInt()
                            if (progress != lastProgress) {
                                lastProgress = progress
                                onProgress(progress)
                            }
                        }
                    }
                }
            }
        }
        onProgress(100)
    }

    private fun broadcastResult(context: Context, success: Boolean, message: String) {
        context.sendBroadcast(
            Intent(ApiHandler.ACTION_INSTALL_RESULT)
                .setPackage(context.packageName)
                .putExtra(UpdateInstallReceiver.EXTRA_IS_PORTAL_UPDATE, true)
                .putExtra(ApiHandler.EXTRA_INSTALL_SUCCESS, success)
                .putExtra(ApiHandler.EXTRA_INSTALL_MESSAGE, message),
        )
    }

    private fun digestFile(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun getArchivePackageName(context: Context, apkFile: File): String? {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
        return packageInfo?.packageName
    }

    private fun getInstalledVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: Exception) {
            -1L
        }
    }

    private fun cacheUpdate(context: Context, info: UpdateInfo) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_CACHED_VERSION, info.latestVersion)
            .putLong(KEY_CACHED_VERSION_CODE, info.versionCode)
            .putString(KEY_CACHED_PACKAGE_NAME, info.packageName)
            .putString(KEY_CACHED_APK_URL, info.apkUrl)
            .putString(KEY_CACHED_CHECKSUM, info.checksum)
            .apply()
    }

    private fun clearCachedUpdate(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_CACHED_VERSION)
            .remove(KEY_CACHED_VERSION_CODE)
            .remove(KEY_CACHED_PACKAGE_NAME)
            .remove(KEY_CACHED_APK_URL)
            .remove(KEY_CACHED_CHECKSUM)
            .apply()
    }

    private fun markChecked(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
            .apply()
    }
}
