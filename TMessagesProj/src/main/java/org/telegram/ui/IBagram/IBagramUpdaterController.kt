package org.telegram.ui.IBagram

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.BetaUpdate
import org.telegram.messenger.BuildConfig
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.LaunchActivity
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GitHub Releases OTA updater for iBagram (ByteFlipper-58/iBagram).
 * Checks /releases/latest, selects the best APK matching the device's primary ABI
 * (with fallback to universal), downloads with progress to internal FileProvider cache,
 * and integrates with Telegram's native UpdateLayoutWrapper & LaunchActivity update hooks.
 */
class IBagramUpdaterController private constructor() {

    enum class CheckResult {
        UPDATE_AVAILABLE,
        UP_TO_DATE,
        FAILED,
    }

    @Volatile
    private var version: String? = null

    @Volatile
    private var versionCode: Int = 0

    @Volatile
    private var changelog: String? = null

    @Volatile
    private var fileUrl: String? = null

    @Volatile
    private var fileName: String? = null

    @Volatile
    private var fileSize: Long = 0L

    @Volatile
    private var matchedAbi: String? = null

    @Volatile
    private var filePath: String? = null

    @Volatile
    private var lastCheck: Long = 0L

    @Volatile
    private var firstCheck: Boolean = true

    @Volatile
    private var checkingForUpdate: Boolean = false

    @Volatile
    private var downloading: Boolean = false

    @Volatile
    private var downloadingProgress: Float = 0f

    private val cancelRequested = AtomicBoolean(false)

    private val scheduledUpdateCheck = Runnable {
        if (isAutoCheckEnabled) {
            checkForUpdate(force = false, whenDone = null)
        }
    }

    init {
        load()
    }

    private fun getPrefs(): SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE)

    var isAutoCheckEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            getPrefs().edit().putBoolean(KEY_AUTO_CHECK, value).apply()
            if (!value) {
                AndroidUtilities.cancelRunOnUIThread(scheduledUpdateCheck)
            }
        }

    val isChecking: Boolean
        get() = checkingForUpdate

    val isDownloading: Boolean
        get() = downloading

    val downloadingProgressValue: Float
        get() = downloadingProgress

    val updateFileSize: Long
        get() = fileSize

    val updateAbi: String?
        get() = matchedAbi

    val currentInstalledVersion: String
        get() = getCurrentVersion()

    private fun load() {
        val prefs = getPrefs()
        version = prefs.getString(KEY_VERSION, null)
        versionCode = prefs.getInt(KEY_VERSION_CODE, 0)
        changelog = prefs.getString(KEY_CHANGELOG, null)
        fileUrl = prefs.getString(KEY_FILE_URL, null)
        fileName = prefs.getString(KEY_FILE_NAME, null)
        fileSize = prefs.getLong(KEY_FILE_SIZE, 0L)
        matchedAbi = prefs.getString(KEY_ABI, null)
        filePath = prefs.getString(KEY_FILE_PATH, null)
        lastCheck = prefs.getLong(KEY_LAST_CHECK, 0L)

        val currentVer = getCurrentVersion()
        val storedVer = version
        val staleVersion = storedVer.isNullOrEmpty() || compareVersions(storedVer, currentVer) <= 0
        if (staleVersion) {
            clearPendingUpdate(deleteFile = true)
            cleanupOldUpdateFiles(keepPath = null)
        } else {
            val existingPath = filePath
            if (!existingPath.isNullOrEmpty() && !File(existingPath).exists()) {
                filePath = null
                save()
            }
        }
    }

    private fun save() {
        val e = getPrefs().edit()
        putOrRemove(e, KEY_VERSION, version)
        putOrRemove(e, KEY_CHANGELOG, changelog)
        putOrRemove(e, KEY_FILE_URL, fileUrl)
        putOrRemove(e, KEY_FILE_NAME, fileName)
        putOrRemove(e, KEY_ABI, matchedAbi)
        putOrRemove(e, KEY_FILE_PATH, filePath)
        if (versionCode == 0) e.remove(KEY_VERSION_CODE) else e.putInt(KEY_VERSION_CODE, versionCode)
        if (fileSize <= 0L) e.remove(KEY_FILE_SIZE) else e.putLong(KEY_FILE_SIZE, fileSize)
        if (lastCheck <= 0L) e.remove(KEY_LAST_CHECK) else e.putLong(KEY_LAST_CHECK, lastCheck)
        e.apply()
    }

    private fun putOrRemove(editor: SharedPreferences.Editor, key: String, value: String?) {
        if (value.isNullOrEmpty()) editor.remove(key) else editor.putString(key, value)
    }

    private fun clearPendingUpdate(deleteFile: Boolean) {
        if (deleteFile) {
            deleteFileQuietly(filePath)
        }
        version = null
        versionCode = 0
        changelog = null
        fileUrl = null
        fileName = null
        fileSize = 0L
        matchedAbi = null
        filePath = null
        save()
    }

    fun getUpdate(): BetaUpdate? {
        val ver = version ?: return null
        if (versionCode <= 0 || fileUrl.isNullOrEmpty()) return null
        if (compareVersions(ver, getCurrentVersion()) <= 0) {
            clearPendingUpdate(deleteFile = true)
            return null
        }
        return BetaUpdate(ver, versionCode, changelog)
    }

    fun getDownloadedFile(): File? {
        val path = filePath ?: return null
        val file = File(path)
        if (!file.exists() || file.length() <= 0L) {
            filePath = null
            save()
            return null
        }
        return file
    }

    fun checkForUpdate(force: Boolean, whenDone: Runnable?) {
        checkForUpdateWithResult(force) { _ ->
            whenDone?.run()
        }
    }

    fun checkForUpdateWithResult(force: Boolean, onResult: ((CheckResult) -> Unit)?) {
        if (checkingForUpdate) {
            return
        }
        if (!force && !isAutoCheckEnabled) {
            onResult?.invoke(if (getUpdate() != null) CheckResult.UPDATE_AVAILABLE else CheckResult.UP_TO_DATE)
            return
        }

        val effectiveForce = force || firstCheck
        val interval = if (ApplicationLoader.mainInterfacePaused) CHECK_INTERVAL_PAUSED else CHECK_INTERVAL
        if (!effectiveForce && System.currentTimeMillis() - lastCheck < interval) {
            onResult?.invoke(if (getUpdate() != null) CheckResult.UPDATE_AVAILABLE else CheckResult.UP_TO_DATE)
            return
        }

        checkingForUpdate = true
        firstCheck = false

        Utilities.globalQueue.postRunnable {
            val responseBody = fetchLatestReleaseJson()
            AndroidUtilities.runOnUIThread {
                checkingForUpdate = false
                if (responseBody == null) {
                    onResult?.invoke(CheckResult.FAILED)
                    return@runOnUIThread
                }
                handleReleaseResponse(responseBody, showPopupIfAuto = (onResult == null), onResult = onResult)
            }
        }
    }

    private fun handleReleaseResponse(
        rawJson: String,
        showPopupIfAuto: Boolean,
        onResult: ((CheckResult) -> Unit)?,
    ) {
        try {
            val json = JSONObject(rawJson)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                lastCheck = System.currentTimeMillis()
                save()
                onResult?.invoke(if (getUpdate() != null) CheckResult.UPDATE_AVAILABLE else CheckResult.UP_TO_DATE)
                return
            }

            val tagName = json.optString("tag_name", "").trim()
            val remoteVersion = normalizeVersion(tagName)
            if (remoteVersion.isEmpty()) {
                onResult?.invoke(CheckResult.FAILED)
                return
            }

            val assets = json.optJSONArray("assets")
            val asset = selectBestApkAsset(assets)
            val currentVer = getCurrentVersion()
            val currentCode = getCurrentVersionCode()
            val prevVersion = this.version
            val prevCode = this.versionCode

            if (asset != null && compareVersions(remoteVersion, currentVer) > 0) {
                val syntheticCode = computeSyntheticVersionCode(remoteVersion, currentCode)
                val formattedChangelog = formatChangelog(json.optString("body", ""))

                val isDifferentVersion = !TextUtils.equals(prevVersion, remoteVersion)
                if (isDifferentVersion) {
                    deleteFileQuietly(filePath)
                    filePath = null
                    cleanupOldUpdateFiles(keepPath = null)
                }

                version = remoteVersion
                versionCode = syntheticCode
                changelog = formattedChangelog
                fileUrl = asset.downloadUrl
                fileName = asset.name
                fileSize = asset.size
                matchedAbi = asset.abi
                lastCheck = System.currentTimeMillis()
                save()

                if (prevCode != syntheticCode || isDifferentVersion) {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
                }

                scheduleNextCheck()
                if (onResult != null) {
                    onResult.invoke(CheckResult.UPDATE_AVAILABLE)
                } else if (showPopupIfAuto && isDifferentVersion && !ApplicationLoader.mainInterfacePaused) {
                    val context: Context? = LaunchActivity.instance ?: ApplicationLoader.applicationContext
                    val pending = getUpdate()
                    if (context != null && pending != null) {
                        ApplicationLoader.applicationLoaderInstance.showCustomUpdateAppPopup(
                            context,
                            pending,
                            UserConfig.selectedAccount,
                        )
                    }
                }
            } else {
                val hadUpdate = prevVersion != null
                clearPendingUpdate(deleteFile = true)
                lastCheck = System.currentTimeMillis()
                save()
                if (hadUpdate) {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
                }
                scheduleNextCheck()
                onResult?.invoke(CheckResult.UP_TO_DATE)
            }
        } catch (e: Exception) {
            FileLog.e("IBagramUpdater: failed to parse GitHub release JSON", e)
            onResult?.invoke(CheckResult.FAILED)
        }
    }

    private fun scheduleNextCheck() {
        AndroidUtilities.cancelRunOnUIThread(scheduledUpdateCheck)
        if (isAutoCheckEnabled) {
            AndroidUtilities.runOnUIThread(scheduledUpdateCheck, CHECK_INTERVAL)
        }
    }

    fun downloadUpdate() {
        downloadUpdateInternal(triedRefreshing = false)
    }

    private fun downloadUpdateInternal(triedRefreshing: Boolean) {
        if (downloading) return
        if (getDownloadedFile() != null) {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
            return
        }

        val url = fileUrl
        val targetVersion = version
        if (url.isNullOrEmpty() || targetVersion.isNullOrEmpty()) {
            if (!triedRefreshing) {
                checkForUpdateWithResult(force = true) { result ->
                    if (result == CheckResult.UPDATE_AVAILABLE) {
                        downloadUpdateInternal(triedRefreshing = true)
                    }
                }
            }
            return
        }

        cancelRequested.set(false)
        downloading = true
        downloadingProgress = 0f
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading)

        Utilities.globalQueue.postRunnable {
            val destFile = downloadApkWithRedirects(url, targetVersion, fileSize)
            AndroidUtilities.runOnUIThread {
                val wasCancelled = cancelRequested.get()
                downloading = false
                if (destFile != null && destFile.exists() && destFile.length() > 0L && !wasCancelled) {
                    deleteFileQuietly(filePath)
                    filePath = destFile.absolutePath
                    downloadingProgress = 1f
                    save()
                    cleanupOldUpdateFiles(keepPath = destFile.absolutePath)
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
                } else {
                    downloadingProgress = 0f
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
                    if (!wasCancelled) {
                        showDownloadErrorBulletin()
                    }
                }
            }
        }
    }

    fun cancelDownloadingUpdate() {
        if (!downloading) return
        cancelRequested.set(true)
        downloading = false
        downloadingProgress = 0f
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable)
    }

    fun installUpdate(activity: Activity, file: File? = getDownloadedFile()) {
        if (file == null || !file.exists()) return
        AndroidUtilities.openForView(
            file,
            "iBagram.apk",
            "application/vnd.android.package-archive",
            activity,
            null,
            false,
        )
    }

    private fun showDownloadErrorBulletin() {
        val fragment = LaunchActivity.getSafeLastFragment() ?: return
        try {
            BulletinFactory.of(fragment)
                .createErrorBulletin(LocaleController.getString(R.string.IBagramUpdateDownloadFailed))
                .show()
        } catch (e: Exception) {
            FileLog.e(e)
        }
    }

    private fun fetchLatestReleaseJson(): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "iBagram/${getCurrentVersion()} (Android)")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                FileLog.e("IBagramUpdater: GitHub API returned HTTP $code")
                return null
            }
            BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                val sb = StringBuilder()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    sb.append(line).append('\n')
                }
                sb.toString()
            }
        } catch (e: Exception) {
            FileLog.e("IBagramUpdater: failed to query latest release", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadApkWithRedirects(initialUrl: String, targetVersion: String, expectedSize: Long): File? {
        val cacheDir = getInternalProviderCacheDir() ?: return null
        val safeVer = targetVersion.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val finalFile = File(cacheDir, "ibagram-update-$safeVer.apk")
        val partFile = File(cacheDir, "ibagram-update-$safeVer.apk.part")
        deleteFileQuietly(partFile.absolutePath)

        var currentUrl = initialUrl
        var redirects = 0
        var conn: HttpURLConnection? = null

        return try {
            while (redirects < MAX_REDIRECTS) {
                if (cancelRequested.get()) return null
                conn?.disconnect()
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "iBagram/${getCurrentVersion()} (Android)")
                    setRequestProperty("Accept", "application/octet-stream")
                }
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    val location = conn.getHeaderField("Location") ?: return null
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    FileLog.e("IBagramUpdater: download returned HTTP $code")
                    return null
                }
                break
            }

            val activeConn = conn ?: return null
            val contentLength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                activeConn.contentLengthLong
            } else {
                activeConn.contentLength.toLong()
            }
            val totalSize = if (contentLength > 0L) contentLength else expectedSize

            var downloaded = 0L
            var lastPostedPercent = -1
            var lastPostedTime = 0L

            BufferedInputStream(activeConn.inputStream, 32_768).use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(32_768)
                    while (true) {
                        if (cancelRequested.get()) {
                            deleteFileQuietly(partFile.absolutePath)
                            return null
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        if (totalSize > 0L) {
                            val progress = Utilities.clamp01(downloaded.toFloat() / totalSize.toFloat())
                            val percent = (progress * 100f).toInt()
                            val now = System.currentTimeMillis()
                            if (percent != lastPostedPercent || now - lastPostedTime >= 80L) {
                                lastPostedPercent = percent
                                lastPostedTime = now
                                downloadingProgress = progress
                                AndroidUtilities.runOnUIThread {
                                    if (downloading) {
                                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading)
                                    }
                                }
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (cancelRequested.get() || downloaded <= 0L) {
                deleteFileQuietly(partFile.absolutePath)
                return null
            }

            if (finalFile.exists()) {
                finalFile.delete()
            }
            if (!partFile.renameTo(finalFile)) {
                FileLog.e("IBagramUpdater: failed to rename downloaded APK")
                deleteFileQuietly(partFile.absolutePath)
                return null
            }
            finalFile
        } catch (e: Exception) {
            FileLog.e("IBagramUpdater: APK download error", e)
            deleteFileQuietly(partFile.absolutePath)
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Uses files/cache which is explicitly declared in res/xml/provider_paths.xml
     * as <files-path name="cache" path="/cache/"/> so FileProvider.getUriForFile works on all API levels.
     */
    private fun getInternalProviderCacheDir(): File? {
        val dir = File(ApplicationLoader.applicationContext.filesDir, "cache")
        if (!dir.exists() && !dir.mkdirs()) {
            return null
        }
        return dir
    }

    private fun cleanupOldUpdateFiles(keepPath: String?) {
        val dir = getInternalProviderCacheDir() ?: return
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("ibagram-update-") && file.absolutePath != keepPath) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun deleteFileQuietly(path: String?) {
        if (path.isNullOrEmpty()) return
        try {
            File(path).delete()
        } catch (_: Exception) {
        }
    }

    private data class ApkAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
        val abi: String,
    )

    private fun selectBestApkAsset(assets: JSONArray?): ApkAsset? {
        if (assets == null || assets.length() == 0) return null
        val apks = ArrayList<ApkAsset>()
        for (i in 0 until assets.length()) {
            val obj = assets.optJSONObject(i) ?: continue
            val name = obj.optString("name", "")
            val url = obj.optString("browser_download_url", "")
            val size = obj.optLong("size", 0L)
            if (name.lowercase(Locale.ROOT).endsWith(".apk") && url.isNotEmpty()) {
                apks.add(ApkAsset(name, url, size, detectAbiFromName(name)))
            }
        }
        if (apks.isEmpty()) return null

        val supportedAbis = Build.SUPPORTED_ABIS ?: emptyArray()
        for (abi in supportedAbis) {
            val match = apks.firstOrNull { it.abi.equals(abi, ignoreCase = true) }
            if (match != null) return match
        }
        return apks.firstOrNull { it.abi == "universal" } ?: apks.first()
    }

    private fun detectAbiFromName(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("arm64-v8a") || lower.contains("arm64") -> "arm64-v8a"
            lower.contains("armeabi-v7a") || lower.contains("armeabi") -> "armeabi-v7a"
            lower.contains("x86_64") -> "x86_64"
            lower.contains("x86") -> "x86"
            lower.contains("universal") -> "universal"
            else -> "universal"
        }
    }

    private fun formatChangelog(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        val sb = StringBuilder()
        var skippingSection = false
        for (rawLine in rawBody.lines()) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.startsWith("## ")) {
                val lowerHeading = trimmed.lowercase(Locale.ROOT)
                skippingSection = lowerHeading.contains("which apk") ||
                    lowerHeading.contains("verification") ||
                    lowerHeading.contains("checksum")
                if (skippingSection) continue
                val title = trimmed.removePrefix("## ").trim()
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("**").append(title).append("**")
                continue
            }
            if (skippingSection) continue
            if (trimmed.startsWith("# ")) {
                // Skip top-level release title (already shown in dialog header)
                continue
            }
            if (trimmed.startsWith("### ")) {
                val sub = trimmed.removePrefix("### ").trim()
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("**").append(sub).append("**")
                continue
            }
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append("• ").append(trimmed.substring(2).trim())
                continue
            }
            if (trimmed.isEmpty()) {
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) {
                    sb.append('\n')
                }
            } else {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(trimmed)
            }
        }
        val cleaned = sb.toString().trim()
        return cleaned.ifEmpty { null }
    }

    private fun getCurrentVersion(): String {
        return try {
            val info = ApplicationLoader.applicationContext.packageManager
                .getPackageInfo(ApplicationLoader.applicationContext.packageName, 0)
            normalizeVersion(info.versionName ?: BuildConfig.BUILD_VERSION_STRING)
        } catch (e: Exception) {
            FileLog.e(e)
            normalizeVersion(BuildConfig.BUILD_VERSION_STRING)
        }
    }

    @Suppress("DEPRECATION")
    private fun getCurrentVersionCode(): Int {
        return try {
            val info = ApplicationLoader.applicationContext.packageManager
                .getPackageInfo(ApplicationLoader.applicationContext.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                info.versionCode
            }
        } catch (e: Exception) {
            FileLog.e(e)
            0
        }
    }

    companion object {
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/ByteFlipper-58/iBagram/releases/latest"
        private const val PREFS_NAME = "ibagram_updater"
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_VERSION = "version"
        private const val KEY_VERSION_CODE = "version_code"
        private const val KEY_CHANGELOG = "changelog"
        private const val KEY_FILE_URL = "file_url"
        private const val KEY_FILE_NAME = "file_name"
        private const val KEY_FILE_SIZE = "file_size"
        private const val KEY_ABI = "abi"
        private const val KEY_FILE_PATH = "file_path"
        private const val KEY_LAST_CHECK = "last_check"

        private const val CHECK_INTERVAL = 1000L * 60L * 60L * 2L // 2 hours
        private const val CHECK_INTERVAL_PAUSED = 1000L * 60L * 60L * 24L // 24 hours
        private const val MAX_REDIRECTS = 6

        @Volatile
        private var instance: IBagramUpdaterController? = null

        @JvmStatic
        fun getInstance(): IBagramUpdaterController =
            instance ?: synchronized(this) {
                instance ?: IBagramUpdaterController().also { instance = it }
            }

        @JvmStatic
        fun normalizeVersion(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.trim().removePrefix("v").removePrefix("V").trim()
        }

        /**
         * Compares dot/dash-separated numeric version strings (e.g. 13.4.10 > 13.4.6, 13.4.6.1 > 13.4.6).
         */
        @JvmStatic
        fun compareVersions(a: String, b: String): Int {
            val partsA = normalizeVersion(a).split(Regex("[.\\-_]")).mapNotNull { it.toIntOrNull() }
            val partsB = normalizeVersion(b).split(Regex("[.\\-_]")).mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(partsA.size, partsB.size)
            for (i in 0 until maxLen) {
                val va = if (i < partsA.size) partsA[i] else 0
                val vb = if (i < partsB.size) partsB[i] else 0
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        private fun computeSyntheticVersionCode(remoteVersion: String, currentVersionCode: Int): Int {
            val parts = normalizeVersion(remoteVersion).split(Regex("[.\\-_]")).mapNotNull { it.toIntOrNull() }
            val encoded = parts.fold(0) { acc, part -> acc * 100 + part.coerceIn(0, 99) }
            return maxOf(currentVersionCode + 1, encoded)
        }
    }
}
