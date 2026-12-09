package com.miloco.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class OtaReleaseManifest(
    val versionCode: Long,
    val versionName: String,
    val apkFileName: String = "miloco-latest.apk",
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long = 0L,
    val releasedAt: String = "",
    val changelog: String = "",
)

data class OtaCheckResult(
    val currentVersionCode: Long,
    val currentVersionName: String,
    val manifest: OtaReleaseManifest,
    val resolvedBaseUrl: String,
    val updateAvailable: Boolean,
)

data class OtaDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val stageLabel: String,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

enum class OtaInstallDispatchOutcome {
    INSTALLER_LAUNCHED,
    NEED_UNKNOWN_SOURCES_PERMISSION,
}

/**
 * Local LAN 1-tap OTA self-updater (`latest.json` + streaming SHA-256 verification + `FileProvider`).
 * Uses the user-configured update feed URL (`scripts/publish-local-ota.sh` + `scripts/serve-local-ota.py`).
 */
object LocalOtaUpdater {
    private const val PREFS_NAME = "miloco_ota_prefs"
    private const val KEY_CUSTOM_SERVER = "ota_custom_base_url"

    val DEFAULT_PROBE_URLS: List<String> = emptyList()

    internal val json = Json { ignoreUnknownKeys = true }

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun savedCustomBaseUrl(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_SERVER, "")
            .orEmpty()
            .trim()

    fun saveCustomBaseUrl(context: Context, rawUrl: String) {
        val clean = normalizeBaseUrl(rawUrl)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_SERVER, clean)
            .apply()
    }

    fun currentAppVersion(context: Context): Pair<Long, String> {
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
        val name = pkgInfo.versionName ?: "3.2.0"
        return code to name
    }

    internal fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
        return withScheme.removeSuffix("/latest.json").trimEnd('/')
    }

    internal fun candidateBaseUrls(customUrl: String): List<String> {
        val clean = normalizeBaseUrl(customUrl)
        return if (clean.isNotEmpty()) {
            (listOf(clean) + DEFAULT_PROBE_URLS).distinct()
        } else {
            DEFAULT_PROBE_URLS
        }
    }

    internal fun parseManifest(rawJson: String): OtaReleaseManifest {
        val parsed = json.decodeFromString(OtaReleaseManifest.serializer(), rawJson)
        require(parsed.versionCode > 0L) { "更新清单缺少有效 versionCode" }
        require(parsed.versionName.isNotBlank()) { "更新清单缺少 versionName" }
        require(parsed.apkUrl.isNotBlank()) { "更新清单缺少 apkUrl" }
        require(parsed.sha256.trim().length == 64 && parsed.sha256.trim().all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            "更新清单 SHA-256 格式无效"
        }
        return parsed
    }

    internal fun resolveApkDownloadUrl(resolvedBaseUrl: String, apkUrl: String): String {
        val trimmed = apkUrl.trim()
        val finalUrl = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            val base = normalizeBaseUrl(resolvedBaseUrl)
            val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            "$base$path"
        }
        val uri = URI(finalUrl)
        require(uri.scheme == "http" || uri.scheme == "https") { "不支持的更新下载地址协议: ${uri.scheme}" }
        require(!uri.host.isNullOrBlank()) { "更新下载地址缺少主机名" }
        return finalUrl
    }

    internal fun isUpdateAvailable(currentVersionCode: Long, remoteVersionCode: Long): Boolean =
        remoteVersionCode > currentVersionCode

    suspend fun checkForUpdate(
        context: Context,
        overrideBaseUrl: String? = null,
    ): OtaCheckResult = withContext(Dispatchers.IO) {
        val (curCode, curName) = currentAppVersion(context)
        val candidates = candidateBaseUrls(overrideBaseUrl ?: savedCustomBaseUrl(context))
        if (candidates.isEmpty()) {
            throw IllegalStateException("请先在「更新来源」中配置局域网 OTA 更新服务地址（例如 http://192.168.1.100:18390）")
        }
        var lastError: Throwable? = null
        for (base in candidates) {
            try {
                val req = Request.Builder()
                    .url("$base/latest.json")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("更新服务返回 HTTP ${resp.code}")
                    }
                    val body = resp.body?.string().orEmpty()
                    val manifest = parseManifest(body)
                    return@withContext OtaCheckResult(
                        currentVersionCode = curCode,
                        currentVersionName = curName,
                        manifest = manifest,
                        resolvedBaseUrl = base,
                        updateAvailable = isUpdateAvailable(curCode, manifest.versionCode),
                    )
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException(
            "无法连接本地更新服务（已探测 ${candidates.joinToString(" / ")}）：${lastError?.message ?: "请确认手机与局域网更新服务器连通"}",
            lastError,
        )
    }

    suspend fun downloadAndVerifyApk(
        context: Context,
        check: OtaCheckResult,
        onProgress: (OtaDownloadProgress) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val manifest = check.manifest
        val downloadUrl = resolveApkDownloadUrl(check.resolvedBaseUrl, manifest.apkUrl)
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeName = manifest.apkFileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .filter { it.isLetterOrDigit() || it in setOf('.', '_', '-') }
            .ifEmpty { "miloco-${manifest.versionName}.apk" }
        val finalFile = File(updatesDir, safeName)
        val expectedHash = manifest.sha256.trim().lowercase()

        // Reuse already verified APK if user just toggled unknown-sources permission and tapped Install again!
        if (finalFile.isFile && finalFile.length() > 0L && computeFileSha256(finalFile) == expectedHash) {
            if (runCatching { verifyApkArchiveMatchesInstalledApp(context, finalFile, manifest.versionCode) }.isSuccess) {
                onProgress(OtaDownloadProgress(finalFile.length(), finalFile.length(), "已复用本地已校验安装包"))
                return@withContext finalFile
            } else {
                finalFile.delete()
            }
        }

        val partFile = File(updatesDir, "$safeName.part")
        if (partFile.exists()) partFile.delete()

        onProgress(OtaDownloadProgress(0L, manifest.sizeBytes.coerceAtLeast(1L), "正在连接本地更新源..."))
        val req = Request.Builder().url(downloadUrl).get().build()
        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("下载 APK 失败 (HTTP ${resp.code})")
            }
            val body = resp.body ?: error("更新服务返回空安装包")
            val totalBytes = body.contentLength().takeIf { it > 0L } ?: manifest.sizeBytes.coerceAtLeast(1L)
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = 0L

            try {
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n
                            if (downloaded - lastReported >= 256 * 1024 || downloaded >= totalBytes) {
                                lastReported = downloaded
                                onProgress(OtaDownloadProgress(downloaded, maxOf(totalBytes, downloaded), "正在高速下载安装包"))
                            }
                        }
                        output.flush()
                    }
                }
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }

            onProgress(OtaDownloadProgress(downloaded, maxOf(totalBytes, downloaded), "正在校验 SHA-256 完整性..."))
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualHash != expectedHash) {
                partFile.delete()
                error("安装包 SHA-256 校验失败，已自动丢弃（预期 ${expectedHash.take(12)}，实际 ${actualHash.take(12)}）")
            }

            onProgress(OtaDownloadProgress(downloaded, maxOf(totalBytes, downloaded), "正在核验安装包包名、版本与签名证书..."))
            try {
                verifyApkArchiveMatchesInstalledApp(context, partFile, manifest.versionCode)
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            // Clean up older cached APKs
            updatesDir.listFiles().orEmpty()
                .filter { it.isFile && it.name != finalFile.name }
                .forEach { runCatching { it.delete() } }

            onProgress(OtaDownloadProgress(downloaded, maxOf(totalBytes, downloaded), "校验通过，准备拉起系统安装"))
            finalFile
        }
    }

    fun dispatchApkInstall(context: Context, apkFile: File): OtaInstallDispatchOutcome {
        verifyApkArchiveMatchesInstalledApp(context, apkFile, expectedVersionCode = null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return OtaInstallDispatchOutcome.NEED_UNKNOWN_SOURCES_PERMISSION
        }
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return OtaInstallDispatchOutcome.INSTALLER_LAUNCHED
    }

    internal fun verifyApkArchiveMatchesInstalledApp(
        context: Context,
        apkFile: File,
        expectedVersionCode: Long?,
    ) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo: PackageInfo = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        }) ?: error("下载的文件不是有效的 Android APK 安装包，已拒绝安装")

        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedCode = currentAppVersion(context).first
        val installedInfo: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, flags)
        }
        validateApkArchiveMetadata(
            expectedPackageName = context.packageName,
            installedVersionCode = installedCode,
            expectedManifestVersionCode = expectedVersionCode,
            installedSignerSha256Set = extractSignerSha256Set(installedInfo),
            archivePackageName = archiveInfo.packageName,
            archiveVersionCode = archiveVersionCode,
            archiveSignerSha256Set = extractSignerSha256Set(archiveInfo),
        )
    }

    internal fun validateApkArchiveMetadata(
        expectedPackageName: String,
        installedVersionCode: Long,
        expectedManifestVersionCode: Long?,
        installedSignerSha256Set: Set<String>,
        archivePackageName: String?,
        archiveVersionCode: Long,
        archiveSignerSha256Set: Set<String>,
    ) {
        if (archivePackageName != expectedPackageName) {
            error("安装包包名不匹配（预期 $expectedPackageName，实际 $archivePackageName），已阻止安装其他应用")
        }
        if (expectedManifestVersionCode != null && archiveVersionCode != expectedManifestVersionCode) {
            error("安装包版本号与更新清单不一致（清单 build $expectedManifestVersionCode，APK 实际 build $archiveVersionCode）")
        }
        if (archiveVersionCode < installedVersionCode) {
            error("拒绝降级安装旧版 APK（当前 build $installedVersionCode，目标 build $archiveVersionCode）")
        }
        if (installedSignerSha256Set.isEmpty() || archiveSignerSha256Set.isEmpty() || installedSignerSha256Set != archiveSignerSha256Set) {
            error("安装包签名证书与当前已安装的 Miloco 不一致，已拦截非同源更新包")
        }
    }

    private fun extractSignerSha256Set(info: PackageInfo): Set<String> {
        val sigBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val arr = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            arr?.map { it.toByteArray() }.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }
        return sigBytes.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    internal fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
