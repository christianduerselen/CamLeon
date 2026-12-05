package de.camleon

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Update from the project's GitHub releases.
 *
 * **Check** ([checkNow]): asks GitHub for the latest release and compares its version with the installed
 * one. Runs once at app start when [de.camleon.stream.CaptureSettings.updateCheck] is on, and on demand.
 * The phone UI then offers the release in a dialog. "Later" hides it until the next app start; "Skip this
 * version" ([ignore], saved) hides it for good — until a release newer than the skipped one appears, or
 * the user asks for it (a manual check, the button in the settings).
 *
 * **Self-update** ([downloadAndInstall], phone UI only): downloads the release's APK, checks it (size,
 * SHA-256 when GitHub lists one, package name, higher version code) and hands it to Android's package
 * installer as an in-place update — settings and the remembered gimbal stay. Android itself verifies the
 * signature (only an APK signed with the same key can replace the app) and may ask for confirmation.
 * The installation ends the running app, so it is refused while stream or recording run, and CamLeon has
 * to be opened again afterwards (a notification offers it, see [UpdateReceiver]): Android does not let an
 * app that was just replaced bring its camera back by itself.
 *
 * Only release builds can update themselves: a debug build has another package name and signature.
 */
object AppUpdate {
    private const val TAG = "AppUpdate"
    private const val REPO = "christianduerselen/CamLeon"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    /** The only place an update APK may come from. */
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    const val ACTION_INSTALL_STATUS = "de.camleon.action.INSTALL_STATUS"
    private const val PREFS = "app_update"
    private const val KEY_PENDING = "pendingVersion"
    private const val KEY_IGNORED = "ignoredVersion"

    data class Release(val version: String, val pageUrl: String, val apkUrl: String?, val apkSize: Long, val sha256: String?)

    sealed interface Check {
        data object Idle : Check
        data object Checking : Check
        data object UpToDate : Check
        data class Available(val release: Release) : Check
        data class Failed(val message: String) : Check
    }

    sealed interface Install {
        data object Idle : Install
        data class Downloading(val percent: Int) : Install
        data object Installing : Install
        data class Failed(val message: String) : Install
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _check = MutableStateFlow<Check>(Check.Idle)
    val check: StateFlow<Check> = _check.asStateFlow()
    private val _install = MutableStateFlow<Install>(Install.Idle)
    val install: StateFlow<Install> = _install.asStateFlow()
    /** Version the user answered with "Later" (until the next app start or the next manual check). */
    private val _dismissed = MutableStateFlow<String?>(null)
    val dismissed: StateFlow<String?> = _dismissed.asStateFlow()
    /** Version the user chose to skip (saved): not offered by itself any more; a newer release is. */
    private val _ignored = MutableStateFlow<String?>(null)
    val ignored: StateFlow<String?> = _ignored.asStateFlow()
    /** The user asked for the dialog (manual check, button in the settings): show it despite "Later" / "Skip". */
    private val _requested = MutableStateFlow(false)
    val requested: StateFlow<Boolean> = _requested.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _ignored.value = prefs?.getString(KEY_IGNORED, null)
        // A downloaded APK is only needed until the installer has taken it: do not keep ~40 MB in the cache.
        scope.launch { runCatching { File(context.applicationContext.cacheDir, "update").deleteRecursively() } }
    }

    /** Whether the dialog for [version] is due, given the three answers above. */
    fun promptDue(version: String, dismissed: String?, ignored: String?, requested: Boolean): Boolean =
        requested || (version != dismissed && version != ignored)

    /** "1.9.0" — the installed version without build suffixes such as "-debug". */
    val installedVersion: String = versionCore(BuildConfig.VERSION_NAME)
    /** What the check compares against; differs from [installedVersion] only for tests in debug builds. */
    @Volatile private var comparedVersion: String = installedVersion

    /** Self-update is possible at all (release build) — whether a release has an APK is a second question. */
    val canSelfUpdate: Boolean = !BuildConfig.DEBUG

    private fun parse(v: String): List<Int>? = Regex("""(\d+)\.(\d+)\.(\d+)""").find(v)?.groupValues?.drop(1)?.map { it.toInt() }
    private fun versionCore(v: String): String = parse(v)?.joinToString(".") ?: v

    /** true when [latest] ("1.10.0", "v1.10.0") is a higher version than [installed]; false when either is unreadable. */
    fun isNewer(latest: String, installed: String): Boolean {
        val a = parse(latest) ?: return false
        val b = parse(installed) ?: return false
        for (i in 0..2) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }

    /**
     * Ask GitHub for the latest release. [byUser] = a manual check: a "Later" given earlier no longer hides
     * the result. [pretendInstalled] (debug builds, for testing the dialog) compares against another version.
     */
    fun checkNow(byUser: Boolean = false, pretendInstalled: String? = null) {
        if (_check.value == Check.Checking) return
        if (_install.value is Install.Downloading || _install.value == Install.Installing) return
        _check.value = Check.Checking
        if (byUser) _dismissed.value = null
        _requested.value = byUser
        comparedVersion = pretendInstalled?.takeIf { BuildConfig.DEBUG && parse(it) != null }?.let(::versionCore) ?: installedVersion
        scope.launch {
            _check.value = runCatching { fetchLatest() }.fold(
                onSuccess = { r -> if (isNewer(r.version, comparedVersion)) Check.Available(r) else Check.UpToDate },
                onFailure = { e -> Log.w(TAG, "check failed: $e"); Check.Failed(e.message ?: e.javaClass.simpleName) },
            )
            Log.i(TAG, "check: ${_check.value} (installed $comparedVersion)")
        }
    }

    /** "Later". */
    fun dismiss(version: String) { _dismissed.value = version; _requested.value = false; if (_install.value is Install.Failed) _install.value = Install.Idle }
    /** "Skip this version": saved; only one version is remembered, a newer release replaces the question. */
    fun ignore(version: String) {
        prefs?.edit()?.putString(KEY_IGNORED, version)?.apply()
        _ignored.value = version
        dismiss(version)
    }
    /** Show the update dialog again (button in the settings), also for a skipped version. */
    fun showAgain() { _dismissed.value = null; _requested.value = true }

    private fun fetchLatest(): Release {
        val c = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "CamLeon")   // GitHub's API refuses requests without one
        }
        try {
            if (c.responseCode != 200) throw IOException("GitHub answered HTTP ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val assets = o.optJSONArray("assets")
            var apk: JSONObject? = null
            for (i in 0 until (assets?.length() ?: 0)) {
                val a = assets!!.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) { apk = a; break }
            }
            return Release(
                version = versionCore(o.getString("tag_name")),
                pageUrl = o.optString("html_url").takeIf { it.startsWith("https://github.com/$REPO/") } ?: RELEASES_PAGE,
                apkUrl = apk?.optString("browser_download_url")?.takeIf { it.startsWith(DOWNLOAD_PREFIX) },
                apkSize = apk?.optLong("size", 0L) ?: 0L,
                sha256 = apk?.optString("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
            )
        } finally { c.disconnect() }
    }

    // ---- self-update ---------------------------------------------------------------------------

    /** Android's per-app switch "install unknown apps"; without it the installer refuses the session. */
    fun needsInstallPermission(context: Context): Boolean = !context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "install permission screen: $it") }
    }

    /** The release page in the phone's browser (manual download, as before). */
    fun openDownloadPage(context: Context) {
        val url = (_check.value as? Check.Available)?.release?.pageUrl ?: RELEASES_PAGE
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Log.w(TAG, "open page: $it") }
    }

    /** Download the available release and hand it to the package installer. Progress and errors: [install]. */
    fun downloadAndInstall(context: Context) {
        val app = context.applicationContext
        val r = (_check.value as? Check.Available)?.release ?: return
        if (_install.value is Install.Downloading || _install.value == Install.Installing) return
        if (!canSelfUpdate || r.apkUrl == null) { _install.value = Install.Failed("this build cannot update itself"); return }
        _install.value = Install.Downloading(0)
        scope.launch {
            runCatching {
                val apk = download(app, r)
                val info = app.packageManager.getPackageArchiveInfo(apk.path, 0) ?: throw IOException("the download is not an app package")
                if (info.packageName != app.packageName) throw IOException("the download is another app (${info.packageName})")
                val installedCode = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
                if (info.longVersionCode <= installedCode) throw IOException("the download is not newer than the installed version")
                // The installation ends this process: nothing may be running that would be cut off.
                if (!CaptureSession.prepareForUpdate()) throw IOException("stream or recording running")
                _install.value = Install.Installing
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PENDING, r.version).commit()
                commit(app, apk)
            }.onFailure { e -> Log.w(TAG, "self-update failed", e); installFailed(app, e.message ?: e.javaClass.simpleName) }
        }
    }

    private fun download(app: Context, r: Release): File {
        val dir = File(app.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
        val f = File(dir, "CamLeon-${r.version}.apk")
        val c = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 20_000
            setRequestProperty("User-Agent", "CamLeon")
        }
        try {
            if (c.responseCode != 200) throw IOException("download answered HTTP ${c.responseCode}")
            val total = r.apkSize.takeIf { it > 0 } ?: c.contentLengthLong
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                        if (pct != shown) { shown = pct; _install.value = Install.Downloading(pct) }
                    }
                }
            }
            if (r.apkSize > 0 && f.length() != r.apkSize) throw IOException("download incomplete (${f.length()} of ${r.apkSize} bytes)")
            val sum = md.digest().joinToString("") { "%02x".format(it) }
            if (r.sha256 != null && !sum.equals(r.sha256, ignoreCase = true)) throw IOException("checksum of the download does not match")
            return f
        } finally { c.disconnect() }
    }

    private fun commit(app: Context, apk: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            // Android 12+: an app updating itself may be installed without the confirmation dialog.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("camleon.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                session.fsync(out)
            }
            val status = PendingIntent.getBroadcast(
                app, id, Intent(app, UpdateReceiver::class.java).setAction(ACTION_INSTALL_STATUS),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),   // the installer fills in the result
            )
            session.commit(status.intentSender)
        }
    }

    /** From [UpdateReceiver]: the installer refused, the user declined, or the session broke. */
    fun installFailed(context: Context, message: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PENDING).apply()
        _install.value = Install.Failed(message)
    }

    /** After the app was replaced: the version a self-update was started for (once), else null. */
    fun takePendingVersion(context: Context): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString(KEY_PENDING, null)?.also { p.edit().remove(KEY_PENDING).apply() }
    }

    /** `update` block of /api/status. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("installed", installedVersion)
        val c = _check.value
        put("state", when (c) { Check.Idle -> "idle"; Check.Checking -> "checking"; Check.UpToDate -> "current"; is Check.Available -> "available"; is Check.Failed -> "failed" })
        (c as? Check.Available)?.release?.let {
            put("latest", it.version); put("pageUrl", it.pageUrl); put("selfUpdate", canSelfUpdate && it.apkUrl != null)
            put("ignored", it.version == _ignored.value)   // the user chose "skip this version" on the phone
        }
        (c as? Check.Failed)?.let { put("error", it.message) }
        when (val i = _install.value) {
            Install.Idle -> {}
            is Install.Downloading -> put("install", JSONObject().put("state", "downloading").put("percent", i.percent))
            Install.Installing -> put("install", JSONObject().put("state", "installing"))
            is Install.Failed -> put("install", JSONObject().put("state", "failed").put("error", i.message))
        }
    }
}
