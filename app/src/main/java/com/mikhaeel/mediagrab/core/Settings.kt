package com.mikhaeel.mediagrab.core

import android.content.Context
import androidx.core.content.edit
import android.content.SharedPreferences
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.VideoProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which yt-dlp build to track.
 *
 * NIGHTLY is the default and it matters: when a site changes its markup, the fix reaches
 * nightly within days, while stable can be weeks behind. That gap is exactly what caused a
 * TikTok link to fail on an engine that was already the latest *stable* release.
 */
enum class EngineChannel { NIGHTLY, STABLE }

/**
 * User preferences. SharedPreferences rather than DataStore: the whole surface is a handful
 * of scalars read on the UI thread at startup, and this keeps the dependency graph small.
 */
object Settings {

    private const val FILE = "mediagrab_settings"

    private const val KEY_AUDIO_FORMAT = "audio_format"
    private const val KEY_VIDEO_PROFILE = "video_profile"
    private const val KEY_MAX_HEIGHT = "max_height"
    private const val KEY_EMBED_SUBS = "embed_subs"
    private const val KEY_AUTO_UPDATE = "auto_update_engine"
    private const val KEY_LAST_UPDATE = "last_engine_update"
    private const val KEY_ASKED_BATTERY = "asked_battery_exemption"
    private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
    private const val KEY_CHANNEL = "engine_channel"
    private const val KEY_AUTO_UPDATE_APP = "auto_update_app"
    private const val KEY_LAST_APP_UPDATE_CHECK = "last_app_update_check"
    private const val KEY_PENDING_UPDATE_CODE = "pending_update_code"
    private const val KEY_PENDING_UPDATE_NAME = "pending_update_name"
    private const val KEY_PENDING_UPDATE_PATH = "pending_update_path"
    private const val KEY_PROMPTED_UPDATE_CODE = "prompted_update_code"
    private const val KEY_PERMISSION_PROMPTED_CODE = "permission_prompted_code"
    private const val KEY_NOTIFIED_UPDATE_CODE = "notified_update_code"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_QUEUE_PAUSED = "queue_paused"
    private const val KEY_OUTPUT_TREE_URI = "output_tree_uri"
    private const val KEY_OUTPUT_FOLDER_LABEL = "output_folder_label"

    private lateinit var prefs: SharedPreferences

    private val _audioFormat = MutableStateFlow(AudioFormat.M4A_BEST)
    val audioFormat: StateFlow<AudioFormat> = _audioFormat.asStateFlow()

    private val _videoProfile = MutableStateFlow(VideoProfile.BEST)
    val videoProfile: StateFlow<VideoProfile> = _videoProfile.asStateFlow()

    /** 0 means unlimited - chase the highest resolution the site offers. */
    private val _maxHeight = MutableStateFlow(0)
    val maxHeight: StateFlow<Int> = _maxHeight.asStateFlow()

    private val _embedSubtitles = MutableStateFlow(true)
    val embedSubtitles: StateFlow<Boolean> = _embedSubtitles.asStateFlow()

    private val _autoUpdateEngine = MutableStateFlow(true)
    val autoUpdateEngine: StateFlow<Boolean> = _autoUpdateEngine.asStateFlow()

    private val _engineChannel = MutableStateFlow(EngineChannel.NIGHTLY)
    val engineChannel: StateFlow<EngineChannel> = _engineChannel.asStateFlow()

    private val _autoUpdateApp = MutableStateFlow(true)
    val autoUpdateApp: StateFlow<Boolean> = _autoUpdateApp.asStateFlow()

    /** When true, transfers wait for an unmetered (normally Wi-Fi) network. */
    private val _wifiOnly = MutableStateFlow(false)
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    /** True while the user paused the whole queue; persisted across process death. */
    private val _queuePaused = MutableStateFlow(false)
    val queuePaused: StateFlow<Boolean> = _queuePaused.asStateFlow()

    /** Persisted SAF tree chosen in Settings, or null for the default MediaStore library. */
    private val _outputTreeUri = MutableStateFlow<String?>(null)
    val outputTreeUri: StateFlow<String?> = _outputTreeUri.asStateFlow()

    private val _outputFolderLabel = MutableStateFlow<String?>(null)
    val outputFolderLabel: StateFlow<String?> = _outputFolderLabel.asStateFlow()

    /** True once [init] has run; WorkManager workers can outlive the Application startup order. */
    fun isInitialized(): Boolean = ::prefs.isInitialized

    @Synchronized
    fun init(context: Context) {
        // WorkManager's startup initializer can initialize us before Application.onCreate.
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        _audioFormat.value = runCatching {
            AudioFormat.valueOf(prefs.getString(KEY_AUDIO_FORMAT, null) ?: AudioFormat.M4A_BEST.name)
        }.getOrDefault(AudioFormat.M4A_BEST)
        _videoProfile.value = runCatching {
            VideoProfile.valueOf(prefs.getString(KEY_VIDEO_PROFILE, null) ?: VideoProfile.BEST.name)
        }.getOrDefault(VideoProfile.BEST)
        _maxHeight.value = prefs.getInt(KEY_MAX_HEIGHT, 0)
        _embedSubtitles.value = prefs.getBoolean(KEY_EMBED_SUBS, true)
        _autoUpdateEngine.value = prefs.getBoolean(KEY_AUTO_UPDATE, true)
        _engineChannel.value = runCatching {
            EngineChannel.valueOf(prefs.getString(KEY_CHANNEL, null) ?: EngineChannel.NIGHTLY.name)
        }.getOrDefault(EngineChannel.NIGHTLY)
        _autoUpdateApp.value = prefs.getBoolean(KEY_AUTO_UPDATE_APP, true)
        _wifiOnly.value = prefs.getBoolean(KEY_WIFI_ONLY, false)
        _queuePaused.value = prefs.getBoolean(KEY_QUEUE_PAUSED, false)
        _outputTreeUri.value = prefs.getString(KEY_OUTPUT_TREE_URI, null)?.takeIf { it.isNotBlank() }
        _outputFolderLabel.value = prefs.getString(KEY_OUTPUT_FOLDER_LABEL, null)?.takeIf { it.isNotBlank() }
    }

    /**
     * Persists the choice and resets the daily throttle. The Settings screen also kicks off
     * an update immediately, so the switch takes effect now rather than at next cold start.
     */
    fun setEngineChannel(value: EngineChannel) {
        _engineChannel.value = value
        prefs.edit { putString(KEY_CHANNEL, value.name) }
        lastEngineUpdate = 0L
    }

    /** First-run only: we ask for the battery exemption once and never nag again. */
    var askedBatteryExemption: Boolean
        get() = prefs.getBoolean(KEY_ASKED_BATTERY, false)
        set(value) = prefs.edit { putBoolean(KEY_ASKED_BATTERY, value) }

    /** Same rule for the notification permission: one ask, then respect the answer. */
    var askedNotifications: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = prefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, value) }

    fun setAudioFormat(value: AudioFormat) {
        _audioFormat.value = value
        prefs.edit { putString(KEY_AUDIO_FORMAT, value.name) }
    }

    fun setVideoProfile(value: VideoProfile) {
        _videoProfile.value = value
        prefs.edit { putString(KEY_VIDEO_PROFILE, value.name) }
    }

    fun setMaxHeight(value: Int) {
        _maxHeight.value = value
        prefs.edit { putInt(KEY_MAX_HEIGHT, value) }
    }

    fun setEmbedSubtitles(value: Boolean) {
        _embedSubtitles.value = value
        prefs.edit { putBoolean(KEY_EMBED_SUBS, value) }
    }

    fun setAutoUpdateEngine(value: Boolean) {
        _autoUpdateEngine.value = value
        prefs.edit { putBoolean(KEY_AUTO_UPDATE, value) }
    }

    var lastEngineUpdate: Long
        get() = prefs.getLong(KEY_LAST_UPDATE, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_UPDATE, value) }

    fun setAutoUpdateApp(value: Boolean) {
        _autoUpdateApp.value = value
        prefs.edit { putBoolean(KEY_AUTO_UPDATE_APP, value) }
    }

    fun setWifiOnly(value: Boolean) {
        _wifiOnly.value = value
        prefs.edit { putBoolean(KEY_WIFI_ONLY, value) }
    }

    fun setQueuePaused(value: Boolean) {
        _queuePaused.value = value
        prefs.edit { putBoolean(KEY_QUEUE_PAUSED, value) }
    }

    fun setOutputFolder(uri: String?, label: String?) {
        _outputTreeUri.value = uri
        _outputFolderLabel.value = label
        prefs.edit {
            if (uri == null) {
                remove(KEY_OUTPUT_TREE_URI)
                remove(KEY_OUTPUT_FOLDER_LABEL)
            } else {
                putString(KEY_OUTPUT_TREE_URI, uri)
                putString(KEY_OUTPUT_FOLDER_LABEL, label)
            }
        }
    }

    /** When the app last asked GitHub for a new release; throttles the check on cold start. */
    var lastAppUpdateCheck: Long
        get() = prefs.getLong(KEY_LAST_APP_UPDATE_CHECK, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_APP_UPDATE_CHECK, value) }

    /** Downloaded, verified app update waiting for the user to approve installation. */
    var pendingUpdateCode: Long
        get() = prefs.getLong(KEY_PENDING_UPDATE_CODE, 0L)
        set(value) = prefs.edit { putLong(KEY_PENDING_UPDATE_CODE, value) }

    var pendingUpdateName: String?
        get() = prefs.getString(KEY_PENDING_UPDATE_NAME, null)
        set(value) = prefs.edit { putString(KEY_PENDING_UPDATE_NAME, value) }

    var pendingUpdatePath: String?
        get() = prefs.getString(KEY_PENDING_UPDATE_PATH, null)
        set(value) = prefs.edit { putString(KEY_PENDING_UPDATE_PATH, value) }

    /** Highest versionCode the foreground app already popped the installer for, so it asks once. */
    var promptedUpdateCode: Long
        get() = prefs.getLong(KEY_PROMPTED_UPDATE_CODE, 0L)
        set(value) = prefs.edit { putLong(KEY_PROMPTED_UPDATE_CODE, value) }

    /** Version for which the one-time "Install unknown apps" settings page was opened. */
    var permissionPromptedCode: Long
        get() = prefs.getLong(KEY_PERMISSION_PROMPTED_CODE, 0L)
        set(value) = prefs.edit { putLong(KEY_PERMISSION_PROMPTED_CODE, value) }

    /** Highest versionCode the "update ready" notification was already posted for. */
    var notifiedUpdateCode: Long
        get() = prefs.getLong(KEY_NOTIFIED_UPDATE_CODE, 0L)
        set(value) = prefs.edit { putLong(KEY_NOTIFIED_UPDATE_CODE, value) }

    fun setPendingUpdate(code: Long, name: String, path: String) {
        val alreadyNotified = notifiedUpdateCode
        prefs.edit {
            putLong(KEY_PENDING_UPDATE_CODE, code)
            putString(KEY_PENDING_UPDATE_NAME, name)
            putString(KEY_PENDING_UPDATE_PATH, path)
            if (alreadyNotified != code) putLong(KEY_NOTIFIED_UPDATE_CODE, 0L)
        }
    }

    fun clearPendingUpdate() {
        prefs.edit {
            remove(KEY_PENDING_UPDATE_CODE)
            remove(KEY_PENDING_UPDATE_NAME)
            remove(KEY_PENDING_UPDATE_PATH)
            remove(KEY_PROMPTED_UPDATE_CODE)
            remove(KEY_PERMISSION_PROMPTED_CODE)
            remove(KEY_NOTIFIED_UPDATE_CODE)
        }
    }

    /** Effective max height for a download spec, translating 0 to "no limit". */
    fun maxHeightOrNull(): Int? = _maxHeight.value.takeIf { it > 0 }
}
