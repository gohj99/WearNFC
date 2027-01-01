package com.gohj99.wearnfc.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

private const val OWNER = "gohj99"
private const val REPOSITORY = "WearNFC"
private const val MIRROR_RELEASE_API =
    "https://api.github.gohj99.site/repos/$OWNER/$REPOSITORY/releases/latest"
private const val OFFICIAL_RELEASE_API =
    "https://api.github.com/repos/$OWNER/$REPOSITORY/releases/latest"
private const val MIRROR_GITHUB_BASE = "https://github.gohj99.site"
private const val OFFICIAL_GITHUB_BASE = "https://github.com"
private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
private const val CHECK_RETRY_DELAY_MS = 5_000L
private const val CONNECT_TIMEOUT_MS = 15_000
private const val RELEASE_READ_TIMEOUT_MS = 30_000
private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000
private const val MAX_APK_BYTES = 250L * 1024L * 1024L

enum class UpdatePhase {
    IDLE,
    CHECKING,
    RETRY_WAIT,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    AWAITING_INSTALL_PERMISSION,
    INSTALLER_OPENED,
    INSTALLING,
    INSTALLED,
    ERROR,
}

data class UpdateRelease(
    val version: String,
    val title: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String,
    val fallbackApkUrl: String,
)

data class UpdateSnapshot(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: UpdateRelease? = null,
    val error: String? = null,
    val openUpdatePage: Boolean = false,
    val hasDownloadedApk: Boolean = false,
)

/** Process-wide update state and operations shared by startup and Compose screens. */
object UpdateManager {
    private val _state = MutableStateFlow(UpdateSnapshot())
    val state: StateFlow<UpdateSnapshot> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var applicationContext: Context? = null
    private var checkJob: Job? = null
    private var operationJob: Job? = null
    private var startupCheckStarted = false
    private var waitingForInstallPermission = false
    private var downloadedApk: File? = null

    /** May be called repeatedly; only the application context is retained. */
    fun initialize(context: Context) {
        if (applicationContext == null) applicationContext = context.applicationContext
    }

    fun checkOnStartup() {
        if (startupCheckStarted) return
        startupCheckStarted = true
        checkForUpdates(openPageWhenAvailable = true)
    }

    fun checkForUpdates(openPageWhenAvailable: Boolean = false) {
        val context = contextOrNull() ?: return
        if (checkJob?.isActive == true) return

        checkJob = scope.launch {
            while (true) {
                updateState { it.copy(phase = UpdatePhase.CHECKING, error = null) }
                try {
                    val release = withContext(Dispatchers.IO) { fetchLatestRelease(context) }
                    updateState {
                        if (release == null) {
                            UpdateSnapshot(phase = UpdatePhase.UP_TO_DATE)
                        } else {
                            UpdateSnapshot(
                                phase = UpdatePhase.AVAILABLE,
                                release = release,
                                openUpdatePage = openPageWhenAvailable,
                            )
                        }
                    }
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    updateState {
                        it.copy(
                            phase = UpdatePhase.RETRY_WAIT,
                            error = error.message ?: error.javaClass.simpleName,
                        )
                    }
                    delay(CHECK_RETRY_DELAY_MS)
                }
            }
        }
    }

    fun consumeAutoOpenRequest() {
        updateState { if (it.openUpdatePage) it.copy(openUpdatePage = false) else it }
    }

    fun downloadAndInstall() {
        val context = contextOrNull() ?: return
        val release = state.value.release ?: return
        if (operationJob?.isActive == true) return

        operationJob = scope.launch {
            updateState {
                it.copy(
                    phase = UpdatePhase.DOWNLOADING,
                    error = null,
                    hasDownloadedApk = false,
                )
            }
            try {
                val apk = withContext(Dispatchers.IO) { downloadApk(context, release) }
                downloadedApk = apk
                updateState { it.copy(phase = UpdatePhase.READY_TO_INSTALL, hasDownloadedApk = true) }
                installDownloadedApk(context, apk)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                downloadedApk = null
                updateState {
                    it.copy(
                        phase = UpdatePhase.ERROR,
                        error = error.message ?: error.javaClass.simpleName,
                        hasDownloadedApk = false,
                    )
                }
            }
        }
    }

    /** Retries installation of a completed download, including the system permission flow. */
    fun installDownloadedUpdate() {
        val context = contextOrNull() ?: return
        val apk = downloadedApk?.takeIf { it.isFile && it.length() > 0L } ?: return
        if (operationJob?.isActive == true) return
        operationJob = scope.launch {
            try {
                installDownloadedApk(context, apk)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateState {
                    it.copy(
                        phase = UpdatePhase.ERROR,
                        error = error.message ?: error.javaClass.simpleName,
                        hasDownloadedApk = true,
                    )
                }
            }
        }
    }

    /** Called when the app returns from Android's per-app install-source settings. */
    fun onActivityResumed() {
        if (!waitingForInstallPermission) return
        waitingForInstallPermission = false
        val context = contextOrNull() ?: return
        val apk = downloadedApk?.takeIf { it.isFile && it.length() > 0L } ?: return
        if (context.packageManager.canRequestPackageInstalls()) {
            launchSystemInstaller(context, apk)
        } else {
            updateState { it.copy(phase = UpdatePhase.READY_TO_INSTALL, hasDownloadedApk = true) }
        }
    }

    private suspend fun installDownloadedApk(context: Context, apk: File) {
        updateState { it.copy(phase = UpdatePhase.INSTALLING, error = null, hasDownloadedApk = true) }
        val installedWithRoot = withContext(Dispatchers.IO) { tryRootInstall(apk) }
        if (installedWithRoot) {
            updateState { it.copy(phase = UpdatePhase.INSTALLED, hasDownloadedApk = true) }
            return
        }
        requestSystemInstaller(context, apk)
    }

    private fun requestSystemInstaller(context: Context, apk: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            waitingForInstallPermission = true
            updateState { it.copy(phase = UpdatePhase.AWAITING_INSTALL_PERMISSION, hasDownloadedApk = true) }
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (error: Exception) {
                waitingForInstallPermission = false
                updateState {
                    it.copy(
                        phase = UpdatePhase.ERROR,
                        error = error.message ?: error.javaClass.simpleName,
                        hasDownloadedApk = true,
                    )
                }
            }
            return
        }
        launchSystemInstaller(context, apk)
    }

    @Suppress("DEPRECATION")
    private fun launchSystemInstaller(context: Context, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk,
            )
            context.startActivity(
                Intent(Intent.ACTION_INSTALL_PACKAGE)
                    .setDataAndType(uri, APK_MIME_TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            updateState { it.copy(phase = UpdatePhase.INSTALLER_OPENED, hasDownloadedApk = true) }
        } catch (error: Exception) {
            updateState {
                it.copy(
                    phase = UpdatePhase.ERROR,
                    error = error.message ?: error.javaClass.simpleName,
                    hasDownloadedApk = true,
                )
            }
        }
    }

    private fun fetchLatestRelease(context: Context): UpdateRelease? {
        val mirrorFailure = try {
            return parseLatestRelease(readReleaseJson(MIRROR_RELEASE_API), context)
        } catch (error: Exception) {
            error
        }

        try {
            return parseLatestRelease(readReleaseJson(OFFICIAL_RELEASE_API), context)
        } catch (error: Exception) {
            val details = listOfNotNull(mirrorFailure.message, error.message)
                .joinToString("; ")
            throw IllegalStateException(
                "Release check failed on the mirror and GitHub: " +
                    details.ifEmpty { error.javaClass.simpleName },
                error,
            )
        }
    }

    private fun readReleaseJson(apiUrl: String): JSONObject {
        val connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = RELEASE_READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "WearNFC-Android")
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("GitHub returned HTTP ${connection.responseCode}")
            }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun parseLatestRelease(json: JSONObject, context: Context): UpdateRelease? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) {
            throw IllegalStateException("Release is not stable")
        }
        val tag = json.optString("tag_name").trim().takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Release tag is missing")
        val currentVersion = context.packageManager
            .getPackageInfo(context.packageName, 0).versionName.orEmpty()
        if (!isVersionNewer(tag, currentVersion)) return null

        val assets = json.optJSONArray("assets") ?: throw IllegalStateException("Release APK is missing")
        val apkAssets = (0 until assets.length()).mapNotNull { index ->
            assets.optJSONObject(index)?.takeIf {
                it.optString("name").endsWith(".apk", ignoreCase = true)
            }
        }
        val asset = apkAssets.firstOrNull { it.optString("name").contains("wear", ignoreCase = true) }
            ?: apkAssets.singleOrNull()
            ?: throw IllegalStateException("Wear APK is missing")
        val sourceUrl = listOf(
            "browser_download_url",
            "mirror_download_url",
            "download_url",
            "url",
        ).asSequence()
            .map { asset.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: throw IllegalStateException("Release APK URL is missing")
        val urls = normalizedDownloadUrls(sourceUrl)
        return UpdateRelease(
            version = tag,
            title = json.optString("name").trim().ifEmpty { tag },
            notes = json.optString("body"),
            pageUrl = json.optString("html_url").trim().ifEmpty {
                "$OFFICIAL_GITHUB_BASE/$OWNER/$REPOSITORY/releases/latest"
            },
            apkUrl = urls.first,
            fallbackApkUrl = urls.second,
        )
    }

    private fun normalizedDownloadUrls(sourceUrl: String): Pair<String, String> {
        val mirror = when {
            sourceUrl.startsWith("$MIRROR_GITHUB_BASE/") -> sourceUrl
            sourceUrl.startsWith("$OFFICIAL_GITHUB_BASE/") ->
                sourceUrl.replaceFirst(OFFICIAL_GITHUB_BASE, MIRROR_GITHUB_BASE)
            else -> null
        }
        val official = when {
            sourceUrl.startsWith("$OFFICIAL_GITHUB_BASE/") -> sourceUrl
            sourceUrl.startsWith("$MIRROR_GITHUB_BASE/") ->
                sourceUrl.replaceFirst(MIRROR_GITHUB_BASE, OFFICIAL_GITHUB_BASE)
            else -> null
        }
        return (mirror ?: throw IllegalStateException("Unsupported release APK URL")) to
            (official ?: throw IllegalStateException("Unsupported release APK URL"))
    }

    private fun isVersionNewer(remote: String, current: String): Boolean {
        val remoteParts = numericVersionParts(remote)
        val currentParts = numericVersionParts(current)
        if (remoteParts.isEmpty() || currentParts.isEmpty()) {
            throw IllegalStateException("Could not parse the installed or release version")
        }
        for (index in 0 until maxOf(remoteParts.size, currentParts.size)) {
            val remotePart = remoteParts.getOrElse(index) { 0L }
            val currentPart = currentParts.getOrElse(index) { 0L }
            if (remotePart != currentPart) return remotePart > currentPart
        }
        return false
    }

    private fun numericVersionParts(version: String): List<Long> =
        Regex("\\d+").findAll(version).mapNotNull { it.value.toLongOrNull() }.toList()

    private fun downloadApk(context: Context, release: UpdateRelease): File {
        val directory = File(context.cacheDir, "updates")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Could not create update cache")
        }
        val safeVersion = release.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val apk = File(directory, "WearNFC-$safeVersion-wear.apk")
        val temporary = File(directory, ".$safeVersion.apk.part")
        apk.delete()
        temporary.delete()

        var lastFailure: Exception? = null
        for (url in listOf(release.apkUrl, release.fallbackApkUrl).distinct()) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", APK_MIME_TYPE)
                setRequestProperty("User-Agent", "WearNFC-Android")
            }
            try {
                if (connection.responseCode !in 200..299) {
                    throw IOException("APK download failed with HTTP ${connection.responseCode}")
                }
                val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
                if (contentType == "text/html" || contentType == "text/plain" ||
                    contentType == "application/json"
                ) {
                    throw IOException("Download returned a non-APK response")
                }
                val expectedLength = connection.contentLengthLong
                if (expectedLength > MAX_APK_BYTES) throw IOException("APK is too large")
                connection.inputStream.use { input ->
                    temporary.outputStream().use { output ->
                        var total = 0L
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_APK_BYTES) throw IOException("APK is too large")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (!isZipFile(temporary)) throw IOException("Downloaded file is not an APK")
                if (temporary.length() == 0L) throw IOException("Downloaded APK is empty")
                if (!temporary.renameTo(apk)) {
                    temporary.copyTo(apk, overwrite = true)
                    temporary.delete()
                }
                return apk
            } catch (error: Exception) {
                lastFailure = error
                temporary.delete()
                apk.delete()
            } finally {
                connection.disconnect()
            }
        }
        throw IOException(
            "APK download failed from the mirror and GitHub: " +
                (lastFailure?.message ?: "unknown error"),
            lastFailure,
        )
    }

    private fun isZipFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val header = ByteArray(4)
        file.inputStream().use { input ->
            if (input.read(header) != header.size) return false
        }
        return header.contentEquals(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) ||
            header.contentEquals(byteArrayOf(0x50, 0x4B, 0x05, 0x06)) ||
            header.contentEquals(byteArrayOf(0x50, 0x4B, 0x07, 0x08))
    }

    private fun tryRootInstall(apk: File): Boolean {
        val rootCheck = runRootCommand("id -u", timeoutSeconds = 5)
        if (rootCheck.first != 0 || rootCheck.second.trim() != "0") return false
        val installResult = runRootCommand(
            "pm install -r ${shellQuote(apk.absolutePath)}",
            timeoutSeconds = 180,
        )
        return installResult.first == 0 && installResult.second.contains("Success", ignoreCase = true)
    }

    private fun runRootCommand(command: String, timeoutSeconds: Long): Pair<Int, String> {
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return -1 to "su unavailable"
        }
        return try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                -1 to process.inputStream.bufferedReader().use { it.readText() }
            } else {
                process.exitValue() to process.inputStream.bufferedReader().use { it.readText() }
            }
        } finally {
            process.destroy()
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun contextOrNull(): Context? = applicationContext

    private inline fun updateState(transform: (UpdateSnapshot) -> UpdateSnapshot) {
        _state.value = transform(_state.value)
    }
}
