package com.mikhaeel.mediagrab.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import com.mikhaeel.mediagrab.BuildConfig
import com.mikhaeel.mediagrab.core.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the self-updater is doing right now. Surfaced in Settings and in the notification. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val versionName: String) : UpdateState
    data class Downloading(val versionName: String, val percent: Int) : UpdateState
    data class ReadyToInstall(val versionName: String, val versionCode: Long) : UpdateState
    /** A PackageInstaller session is being prepared/handed to the system installer. */
    data object Installing : UpdateState
    data class Failed(val message: String) : UpdateState
    /** The release feed cannot be reached (e.g. missing owner/repo configuration). */
    data class Unavailable(val message: String) : UpdateState
}

/**
 * In-app updater driven by GitHub Releases of the public repo (an optional read-only token is
 * sent when one was baked in, e.g. for higher rate limits or a private fork).
 *
 * A push to `main` makes GitHub Actions build and sign a new APK, bump the versionCode, and
 * attach `update.json` plus the APK to a release. This object polls `releases/latest`, compares
 * versionCodes, downloads the APK and verifies it before it is ever offered to the installer:
 *
 *  - SHA-256 must match the digest published in `update.json`.
 *  - package name and versionCode must match what the manifest promised.
 *  - the APK's signing certificate must be identical to the certificate of the installed app,
 *    so a tampered release asset can never be installed over MediaGrab.
 *
 * Installation itself goes through [UpdateInstallActivity] (PackageInstaller session): Android
 * shows its standard confirmation sheet, so no root or device-owner privileges are involved.
 */
object AppUpdater {

    private const val TAG = "AppUpdater"
    private const val API = "https://api.github.com"
    private const val USER_AGENT = "MediaGrab-Updater"
    private const val MANIFEST_ASSET = "update.json"
    private const val UPDATES_DIR = "updates"
    private const val BUFFER_SIZE = 64 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Serializes checks so the periodic worker, launch check and manual tap never overlap. */
    private val checkMutex = Mutex()

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /**
     * Whether this build knows which repo to poll. The repo is public, so GitHub Releases are
     * readable without a token; UPDATE_TOKEN is optional and only raises API rate limits.
     */
    val isConfigured: Boolean
        get() = BuildConfig.UPDATE_OWNER.isNotBlank() && BuildConfig.UPDATE_REPO.isNotBlank()

    /**
     * Called at process start: if a previous run downloaded and verified an update, put the
     * state back so the UI and install path can pick it up without downloading it again.
     */
    fun restorePending(context: Context) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading ||
            current is UpdateState.Installing
        ) return
        val code = Settings.pendingUpdateCode
        val path = Settings.pendingUpdatePath
        val name = Settings.pendingUpdateName
        if (code <= 0) return
        // If we are already running that version (or newer), the install succeeded and the
        // leftover file/settings are just stale state from before the process was replaced.
        if (code <= BuildConfig.VERSION_CODE) {
            clearPending(context)
            return
        }
        if (path != null && name != null && File(path).let { it.isFile && it.length() > 0 }) {
            _state.value = UpdateState.ReadyToInstall(name, code)
            // A new process gets one fresh auto-prompt attempt for a pending version, so an
            // earlier cancelled install (or settings-page detour) is offered again on the
            // next cold start.
            if (Settings.promptedUpdateCode == code) Settings.promptedUpdateCode = 0L
            if (Settings.permissionPromptedCode == code) Settings.permissionPromptedCode = 0L
        } else {
            clearPending(context)
        }
    }

    /**
     * Checks the latest release and, when it is newer than the running app, downloads and
     * verifies it. Safe to call from any dispatcher; all I/O happens on [Dispatchers.IO].
     * If another check is already running, returns immediately with the current state.
     */
    suspend fun checkAndDownload(context: Context): Result<UpdateState> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!isConfigured) {
            val message = "Update channel is not configured in this build."
            _state.value = UpdateState.Unavailable(message)
            return@withContext Result.failure(IllegalStateException(message))
        }

        if (!checkMutex.tryLock()) {
            // The worker or a manual tap is already checking/downloading; just report along.
            return@withContext Result.success(_state.value)
        }

        try {
            val previous = _state.value
            _state.value = UpdateState.Checking
            try {
                val release = apiGetJson(
                    "$API/repos/${BuildConfig.UPDATE_OWNER}/${BuildConfig.UPDATE_REPO}/releases/latest"
                )
                val assets = release.optJSONArray("assets") ?: error("Release has no assets")
                val manifestAsset = findAsset(assets, MANIFEST_ASSET)
                    ?: error("Release is missing $MANIFEST_ASSET")
                val manifest = JSONObject(downloadText(manifestAsset))

                val versionCode = manifest.getLong("versionCode")
                val versionName = manifest.getString("versionName")
                Settings.lastAppUpdateCheck = System.currentTimeMillis()

                if (versionCode <= BuildConfig.VERSION_CODE) {
                    clearPendingLocked(app)
                    _state.value = UpdateState.UpToDate(BuildConfig.VERSION_NAME)
                    return@withContext Result.success(_state.value)
                }

                val expectedSha = manifest.getString("sha256").lowercase()
                val existing = File(app.filesDir, "$UPDATES_DIR/update-$versionCode.apk")
                if (existing.isFile && fileSha256(existing) == expectedSha) {
                    // Already downloaded and intact: just re-announce it.
                    Settings.setPendingUpdate(versionCode, versionName, existing.absolutePath)
                    clearStaleDownloads(app, keepCodes = setOf(versionCode))
                    Settings.promptedUpdateCode = 0L
                    Settings.permissionPromptedCode = 0L
                    _state.value = UpdateState.ReadyToInstall(versionName, versionCode)
                    return@withContext Result.success(_state.value)
                }

                val apkAsset = findAsset(assets, manifest.getString("apk"))
                    ?: error("Release is missing the APK asset")
                val dir = File(app.filesDir, UPDATES_DIR).apply { mkdirs() }
                // Keep the previously verified pending APK until this newer one is verified:
                // if the download fails, the old update must still be installable.
                val keepCodes = setOf(versionCode, Settings.pendingUpdateCode)
                    .filter { it > 0 }.toSet()
                clearStaleDownloads(app, keepCodes)
                val part = File(dir, "update-$versionCode.apk.part")
                val expectedSize = manifest.optLong("size", -1L)

                // A previous run may have finished downloading but been killed before the
                // final rename. Verify that complete file before touching the network.
                var complete = expectedSize > 0 && part.isFile && part.length() == expectedSize &&
                    fileSha256(part) == expectedSha
                if (expectedSize > 0 && part.isFile && part.length() == expectedSize && !complete) {
                    part.delete()
                }

                if (!complete) {
                    val apkUrl = apkAsset.getString("url")
                    var offset = if (part.isFile) part.length() else 0L
                    if (expectedSize > 0 && offset > expectedSize) {
                        part.delete()
                        offset = 0L
                    }
                    var response = requestApk(apkUrl, offset)
                    if (response.code == 416 && offset > 0) {
                        // The server rejected our resume offset (or the asset changed):
                        // start over from zero.
                        response.close()
                        part.delete()
                        offset = 0L
                        response = requestApk(apkUrl, 0L)
                    }
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            if (isTransientHttpCode(resp.code) || isRateLimited(resp)) {
                                throw TransientUpdateException(
                                    "Download failed (HTTP ${resp.code}); will retry"
                                )
                            }
                            error("Download failed (HTTP ${resp.code})")
                        }
                        val append = offset > 0 && resp.code == 206
                        if (!append && offset > 0) {
                            // The server ignored Range and sent the whole file; start clean.
                            part.delete()
                            offset = 0L
                        }
                        val body = resp.body
                        val total = expectedSize.takeIf { it > 0 }
                            ?: (body.contentLength().takeIf { it > 0 }?.let { it + offset } ?: -1L)
                        var downloaded = offset
                        var lastPercent = Int.MIN_VALUE
                        FileOutputStream(part, append).use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    // Stop promptly if WorkManager cancels this worker. The
                                    // partial file is kept so the next check can resume it.
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                    downloaded += read
                                    val percent = if (total > 0) ((downloaded * 100) / total).toInt() else -1
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        _state.value = UpdateState.Downloading(versionName, percent)
                                    }
                                }
                            }
                        }
                    }

                    val actualSha = fileSha256(part)
                    if (actualSha != expectedSha) {
                        part.delete()
                        error("Downloaded update failed its integrity check")
                    }
                    if (expectedSize > 0 && part.length() != expectedSize) {
                        part.delete()
                        error("Downloaded update has the wrong size")
                    }
                }

                try {
                    verifyApk(app, part, versionCode)
                } catch (e: Exception) {
                    // A corrupt/wrong APK will never become valid by retrying; drop it.
                    part.delete()
                    throw e
                }
                if (!part.renameTo(existing)) {
                    existing.delete()
                    if (!part.renameTo(existing)) {
                        error("Could not finalize the downloaded update")
                    }
                }

                Settings.setPendingUpdate(versionCode, versionName, existing.absolutePath)
                // The new verified APK is now the pending one; drop any older APK/parts.
                clearStaleDownloads(app, keepCodes = setOf(versionCode))
                Settings.promptedUpdateCode = 0L
                Settings.permissionPromptedCode = 0L
                _state.value = UpdateState.ReadyToInstall(versionName, versionCode)
                Log.i(TAG, "update $versionName ($versionCode) downloaded and verified")
                Result.success(_state.value)
            } catch (e: CancellationException) {
                // WorkManager stopped us (e.g. network lost). Do not leave "Downloading..."
                // on screen; fall back to the last usable state.
                val pendingName = Settings.pendingUpdateName
                _state.value = when {
                    previous is UpdateState.ReadyToInstall && hasPendingApk() -> previous
                    pendingName != null && hasPendingApk() ->
                        UpdateState.ReadyToInstall(pendingName, Settings.pendingUpdateCode)
                    else -> UpdateState.Idle
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.message}")
                _state.value = bestKnownState(previous, e)
                Result.failure(e)
            }
        } finally {
            checkMutex.unlock()
        }
    }

    /** Status line for the Settings sheet. */
    fun describe(state: UpdateState): String = when (state) {
        UpdateState.Idle ->
            if (isConfigured) "Checks GitHub every 15 minutes, when internet returns, and at app open."
            else "Update channel is not configured in this build."
        UpdateState.Checking -> "Checking GitHub for updates..."
        is UpdateState.UpToDate -> "Up to date (v${state.versionName})."
        is UpdateState.Downloading ->
            if (state.percent >= 0) "Downloading v${state.versionName}... ${state.percent}%"
            else "Downloading v${state.versionName}..."
        is UpdateState.ReadyToInstall -> "Update v${state.versionName} downloaded and verified."
        UpdateState.Installing -> "Opening the system installer..."
        is UpdateState.Failed -> "Update failed: ${state.message}"
        is UpdateState.Unavailable -> state.message
    }

    /**
     * Starts a PackageInstaller session for the verified, pending APK. Must be called from a
     * foreground activity ([UpdateInstallActivity]): the result arrives on [InstallResultReceiver].
     * Copies the APK on [Dispatchers.IO]; the one activity launch is posted to the main thread.
     */
    suspend fun installPending(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        val path = Settings.pendingUpdatePath
        val code = Settings.pendingUpdateCode
        val name = Settings.pendingUpdateName
        val file = if (path != null) File(path) else null
        if (file == null || !file.isFile || code <= 0) {
            clearPending(context)
            val message = "No downloaded update is pending"
            _state.value = UpdateState.Failed(message)
            return@withContext Result.failure(IllegalStateException(message))
        }
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            // One-time Android permission: send the user to the system toggle. The pending
            // update stays ReadyToInstall so the install button does not disappear; once the
            // toggle is on, returning to the app retries automatically.
            withContext(Dispatchers.Main) {
                runCatching {
                    context.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            "package:${context.packageName}".toUri(),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            val message = "Allow \"Install unknown apps\" for MediaGrab, then tap Install again."
            return@withContext Result.failure(IllegalStateException(message))
        }

        // A distinct state from ReadyToInstall so the UI's auto-prompt does not react to a
        // retry, and so a failure after Installing always emits (StateFlow drops equal values).
        _state.value = UpdateState.Installing
        var sessionId = -1
        try {
            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setSize(file.length())
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    session.fsync(out)
                }
                val callback = android.app.PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, InstallResultReceiver::class.java)
                        .setAction(InstallResultReceiver.ACTION_INSTALL_RESULT)
                        .setPackage(context.packageName),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE,
                )
                currentCoroutineContext().ensureActive()
                session.commit(callback.intentSender)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            // Activity went away mid-copy: drop the half-written session, keep the APK.
            if (sessionId >= 0) runCatching { pm.packageInstaller.abandonSession(sessionId) }
            if (_state.value is UpdateState.Installing) {
                _state.value = UpdateState.ReadyToInstall(name ?: "", code)
            }
            throw e
        } catch (e: Exception) {
            if (sessionId >= 0) runCatching { pm.packageInstaller.abandonSession(sessionId) }
            Log.w(TAG, "could not start install session: ${e.message}")
            _state.value = UpdateState.Failed(e.message ?: "Could not start the installer")
            Result.failure(e)
        }
    }

    /** Called by [InstallResultReceiver] when the system installer reports an error. */
    fun installFailed(context: Context, message: String?) {
        _state.value = UpdateState.Failed(message ?: "The system installer rejected the update")
    }

    /** Called by [InstallResultReceiver] after the system installer reports success. */
    fun onInstalled(context: Context) {
        clearPending(context)
        _state.value = UpdateState.Idle
    }

    /** True when a verified, downloaded update APK is still waiting on disk. */
    fun hasPendingApk(): Boolean {
        val code = Settings.pendingUpdateCode
        val path = Settings.pendingUpdatePath
        return code > BuildConfig.VERSION_CODE && path != null &&
            File(path).let { it.isFile && it.length() > 0 }
    }

    /** Removes the downloaded APK and forgets the pending update. */
    fun clearPending(context: Context) {
        Settings.clearPendingUpdate()
        // Never delete files under a check that is currently downloading into that directory.
        if (checkMutex.tryLock()) {
            try {
                clearStaleDownloads(context, keepCodes = emptySet())
            } finally {
                checkMutex.unlock()
            }
        }
    }

    // ---------------------------------------------------------------- internals

    private fun clearPendingLocked(context: Context) {
        Settings.clearPendingUpdate()
        clearStaleDownloads(context, keepCodes = emptySet())
    }

    /**
     * After a failed check, keep a verified update that is already on disk installable instead
     * of replacing it with a transient network error.
     */
    private fun bestKnownState(previous: UpdateState, error: Exception): UpdateState {
        // Only keep the previous ReadyToInstall state if its verified APK is still on disk;
        // the old file can disappear if the user clears storage between checks.
        if (previous is UpdateState.ReadyToInstall && hasPendingApk()) return previous
        val name = Settings.pendingUpdateName
        if (name != null && hasPendingApk()) {
            return UpdateState.ReadyToInstall(name, Settings.pendingUpdateCode)
        }
        return UpdateState.Failed(friendlyError(error))
    }

    private fun Request.Builder.authorizeIfToken(): Request.Builder {
        val token = runCatching { BuildConfig.UPDATE_TOKEN }.getOrNull()
        if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
        return this
    }

    /**
     * GitHub's primary limit sends 403 with X-RateLimit-Remaining: 0, secondary limits send
     * 403 with Retry-After. Both clear up on their own, so they are worth a quick retry.
     */
    private fun isRateLimited(response: Response): Boolean =
        response.code == 403 && (
            response.header("X-RateLimit-Remaining") == "0" ||
                !response.header("Retry-After").isNullOrBlank()
            )

    private fun apiGetJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .authorizeIfToken()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            when {
                response.code == 401 ->
                    error("GitHub rejected the update token (remove or fix UPDATE_TOKEN)")
                isRateLimited(response) ->
                    throw TransientUpdateException("GitHub rate limit reached; will retry")
                response.code == 403 ->
                    error("GitHub refused access to the release feed")
                response.code == 404 ->
                    error("No release found for ${BuildConfig.UPDATE_OWNER}/${BuildConfig.UPDATE_REPO}")
                isTransientHttpCode(response.code) ->
                    throw TransientUpdateException("GitHub returned HTTP ${response.code}; will retry")
                !response.isSuccessful ->
                    error("GitHub returned HTTP ${response.code}")
                else -> return JSONObject(response.body.string())
            }
        }
    }

    /** Opens the release asset download, resuming at [offset] bytes when it is non-zero. */
    private fun requestApk(url: String, offset: Long): Response {
        val builder = Request.Builder()
            .url(url)
            .authorizeIfToken()
            .header("Accept", "application/octet-stream")
            .header("User-Agent", USER_AGENT)
        if (offset > 0) builder.header("Range", "bytes=$offset-")
        return client.newCall(builder.build()).execute()
    }

    private fun downloadText(asset: JSONObject): String {
        val request = Request.Builder()
            .url(asset.getString("url"))
            .authorizeIfToken()
            .header("Accept", "application/octet-stream")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (isTransientHttpCode(response.code) || isRateLimited(response)) {
                    throw TransientUpdateException(
                        "Could not read the release manifest (HTTP ${response.code}); will retry"
                    )
                }
                error("Could not read the release manifest (HTTP ${response.code})")
            }
            return response.body.string()
        }
    }

    private fun findAsset(assets: org.json.JSONArray, name: String): JSONObject? {
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            if (asset.optString("name") == name) return asset
        }
        return null
    }

    private fun clearStaleDownloads(context: Context, keepCodes: Set<Long>) {
        val dir = File(context.filesDir, UPDATES_DIR)
        val keep = buildSet {
            for (code in keepCodes) {
                add("update-$code.apk")
                add("update-$code.apk.part")
            }
        }
        dir.listFiles()?.forEach { file ->
            if (file.name !in keep) file.delete()
        }
    }

    private fun fileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Refuses anything that is not a genuine MediaGrab build signed with the same certificate
     * as the copy already installed on the phone.
     */
    private fun verifyApk(context: Context, apk: File, expectedVersionCode: Long) {
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: error("Downloaded file is not an installable APK")
        if (archive.packageName != context.packageName) error("Update is for a different app")
        if (PackageInfoCompat.getLongVersionCode(archive) != expectedVersionCode) {
            error("Update version does not match the release manifest")
        }
        val newSigners = archive.signingInfo?.apkContentsSigners
            ?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
        val installedSigners = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
        if (installedSigners.isEmpty() || newSigners != installedSigners) {
            error("Update signature does not match the installed app")
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun friendlyError(e: Exception): String = when (e) {
        is UnknownHostException -> "No internet connection to GitHub"
        is SocketTimeoutException -> "GitHub timed out; will retry"
        else -> e.message ?: "Unknown error"
    }
}
