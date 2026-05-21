package com.kardos.tvads

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.ActivityNotFoundException
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.preference.PreferenceManager
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.effect.MatrixTransformation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.kardos.tvads.boot.SettingsManager
import com.kardos.tvads.boot.SettingsManagerConstants
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private var isPlayerInitialized = false

    private val logTag = "USB_PLAYER"
    private val reqStorage = 1001
    private var playbackStarted = false
    private var permissionRequestInFlight = false
    private var allFilesRequestInFlight = false
    private var batteryOptRequestInFlight = false
    private val autostart = true

    private var currentVideoIndex = 0
    private var videoFiles: List<File> = emptyList()

    private val handler = Handler(Looper.getMainLooper())

    private val rotations = listOf(0f, 180f)
    private var rotationState = 0

    private val prefsName = "player_settings"
    private val keyRotation = "rotation_state"

    // Remote cache settings
    private val remoteVideoUrl = "https://pics.kardos.ru/video.mp4"
    private val downloadDir = File("/storage/emulated/0/Download")
    private val cachedVideoName = "tvad_cached_remote.mp4"
    private val keyRemoteEtag = "remote_etag"
    private val keyRemoteLastModified = "remote_last_modified"
    private val keyRemoteLength = "remote_content_length"

    @Volatile
    private var updateCheckInProgress = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ensureAutostartDefaults()
        loadRotationPreference()
        initializePlayer()
        applyRotation()
        ensureStorageAccessThenStart()
    }

    private fun ensureAutostartDefaults() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        SettingsManager(this).setBoolean(SettingsManagerConstants.BOOT_APP_ENABLED, autostart)
        if (!prefs.contains(SettingsManagerConstants.LAUNCH_LIVE_CHANNELS)) {
            SettingsManager(this).setBoolean(SettingsManagerConstants.LAUNCH_LIVE_CHANNELS, false)
        }
        if (!prefs.contains(SettingsManagerConstants.ON_WAKEUP)) {
            SettingsManager(this).setBoolean(SettingsManagerConstants.ON_WAKEUP, autostart)
        }
        if (!prefs.contains(SettingsManagerConstants.LAUNCH_ACTIVITY)) {
            SettingsManager(this).setString(SettingsManagerConstants.LAUNCH_ACTIVITY, packageName)
        }
        if (autostart && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
        }
    }

    private fun ensureStorageAccessThenStart() {
        if (playbackStarted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            if (!allFilesRequestInFlight) {
                allFilesRequestInFlight = true
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
                return
            }
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
            if (!batteryOptRequestInFlight) {
                batteryOptRequestInFlight = true
                requestIgnoreBatteryOptimizations()
                return
            }
        }

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            if (permissionRequestInFlight) return
            permissionRequestInFlight = true
            requestPermissions(needed.toTypedArray(), reqStorage)
            return
        }

        playbackStarted = true
        maybeUpdateRemoteVideo {
            refreshSourceAndStartPlayback()
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(directIntent)
            Log.i(logTag, "Requested direct battery optimization ignore permission")
        } catch (e: ActivityNotFoundException) {
            Log.w(logTag, "Direct battery optimization screen not found, opening generic settings", e)
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Log.e(logTag, "Cannot open battery optimization settings", e2)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqStorage) {
            permissionRequestInFlight = false
            val granted = grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                ensureStorageAccessThenStart()
            } else {
                Log.e(logTag, "Storage permission denied")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isPlayerInitialized) {
            initializePlayer()
            applyRotation()
            if (playbackStarted) {
                playCurrentVideo()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            allFilesRequestInFlight = false
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm.isIgnoringBatteryOptimizations(packageName)) {
            batteryOptRequestInFlight = false
        }
        ensureStorageAccessThenStart()
    }

    private fun initializePlayer() {
        if (isPlayerInitialized) return
        player = ExoPlayer.Builder(this).build()
        playerView = findViewById(R.id.player_view)
        playerView.player = player
        playerView.useController = false
        isPlayerInitialized = true

        @androidx.media3.common.util.UnstableApi
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.e(logTag, "Playback error: ${error.message}")
                playNextVideo()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    playNextVideo()
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_PROG_RED,
            KeyEvent.KEYCODE_DPAD_CENTER -> {
                switchSide()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun switchSide() {
        rotationState = (rotationState + 1) % rotations.size
        applyRotation()
        saveRotationPreference()
    }

    private fun applyRotation() {
        val angle = rotations[rotationState]
        @androidx.media3.common.util.UnstableApi
        try {
            player.setVideoEffects(
                listOf(
                    MatrixTransformation { Matrix().apply { postRotate(angle) } }
                )
            )
            Log.i(logTag, "Video rotation applied: $angle")
        } catch (e: Exception) {
            Log.e(logTag, "Rotation effect failed, fallback to view rotation", e)
            playerView.rotation = angle
            playerView.requestLayout()
        }
    }

    private fun saveRotationPreference() {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().putInt(keyRotation, rotationState).apply()
    }

    private fun loadRotationPreference() {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        rotationState = prefs.getInt(keyRotation, 0)
        if (rotationState >= rotations.size) {
            rotationState = 0
        }
    }

    private fun refreshSourceAndStartPlayback() {
        refreshPlaylistFromCurrentSources()
        if (videoFiles.isEmpty()) {
            Log.i(logTag, "No local videos found in USB or Download")
            return
        }
        currentVideoIndex = 0
        playCurrentVideo()
    }

    private fun refreshPlaylistFromCurrentSources() {
        val usbDevice = findUsbDevice()
        if (usbDevice != null) {
            val videoFolder = findVideoFolder(usbDevice)
            val searchDir = videoFolder ?: usbDevice
            val usbVideos = findVideoFiles(searchDir)
            if (usbVideos.isNotEmpty()) {
                videoFiles = usbVideos
                Log.i(logTag, "Using USB source: ${searchDir.absolutePath}; files=${usbVideos.size}")
                return
            }
        }

        val downloadVideos = findVideoFiles(downloadDir)
        videoFiles = downloadVideos
        Log.i(logTag, "Using Download source: ${downloadDir.absolutePath}; files=${downloadVideos.size}")
    }

    private fun findUsbDevice(): File? {
        return try {
            val storageManager = getSystemService(StorageManager::class.java)
            storageManager?.storageVolumes?.forEach { volume ->
                Log.i(
                    logTag,
                    "Storage: ${volume.getDescription(this)} removable=${volume.isRemovable} path=${volume.directory}"
                )

                if (volume.isRemovable) {
                    val dir = volume.directory
                    if (dir != null && dir.exists() && dir.canRead()) {
                        Log.i(logTag, "Using removable storage")
                        return dir
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.e(logTag, "USB scan error", e)
            null
        }
    }

    private fun findVideoFolder(root: File): File? {
        val folders = listOf("video", "Video", "VIDEO", "Videos", "VIDEOS")
        for (name in folders) {
            val folder = File(root, name)
            if (folder.exists() && folder.isDirectory && folder.canRead()) {
                return folder
            }
        }
        return null
    }

    private fun findVideoFiles(dir: File): List<File> {
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return emptyList()

        val priority = listOf("mp4", "mkv", "m4v", "webm")
        val all = priority + listOf("avi", "mov", "wmv", "flv", "3gp")

        val primary = mutableListOf<File>()
        val other = mutableListOf<File>()

        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.length() > 0) {
                val ext = file.extension.lowercase()
                if (ext in all) {
                    if (ext in priority) primary.add(file) else other.add(file)
                }
            }
        }

        return primary.sortedBy { it.name } + other.sortedBy { it.name }
    }

    private fun isVideoPlayableOnDevice(file: File): Boolean {
        try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            retriever.release()

            // Conservative limits for TV/emulator decoders.
            if (width <= 0 || height <= 0) return false
            if (width > 3840 || height > 2160) {
                Log.w(logTag, "Skip incompatible video size: ${file.name} ${width}x${height}")
                return false
            }
            return true
        } catch (e: Exception) {
            Log.w(logTag, "Skip unreadable video: ${file.name}", e)
            return false
        }
    }

    private fun playCurrentVideo() {
        if (videoFiles.isEmpty()) {
            Log.i(logTag, "Playlist is empty")
            return
        }

        if (currentVideoIndex >= videoFiles.size) {
            currentVideoIndex = 0
        }

        val file = videoFiles[currentVideoIndex]
        if (!isVideoPlayableOnDevice(file)) {
            playNextVideo()
            return
        }
        Log.i(logTag, "Play: ${file.absolutePath}")

        try {
            val item = MediaItem.fromUri(Uri.fromFile(file))
            player.setMediaItem(item)
            player.prepare()
            player.play()
        } catch (e: Exception) {
            Log.e(logTag, "Video start error", e)
            playNextVideo()
        }
    }

    private fun playNextVideo() {
        currentVideoIndex++
        maybeUpdateRemoteVideo {
            handler.postDelayed({
                refreshPlaylistFromCurrentSources()
                if (videoFiles.isNotEmpty()) {
                    if (currentVideoIndex >= videoFiles.size) {
                        currentVideoIndex = 0
                    }
                    playCurrentVideo()
                } else {
                    Log.i(logTag, "No videos after refresh")
                }
            }, 1000)
        }
    }

    private fun maybeUpdateRemoteVideo(onDone: () -> Unit) {
        if (updateCheckInProgress) {
            onDone()
            return
        }

        updateCheckInProgress = true
        Thread {
            try {
                val remoteMeta = fetchRemoteMetadata(remoteVideoUrl)
                if (remoteMeta != null) {
                    val localFile = File(downloadDir, cachedVideoName)
                    val shouldDownload = shouldDownloadRemote(localFile, remoteMeta)
                    if (shouldDownload) {
                        downloadRemoteVideo(remoteVideoUrl, localFile)
                        saveRemoteMetadata(remoteMeta)
                        Log.i(logTag, "Remote cache updated: ${localFile.absolutePath}")
                    } else {
                        Log.i(logTag, "Remote video is not newer")
                    }
                }
            } catch (e: Exception) {
                Log.e(logTag, "Remote update check failed", e)
            } finally {
                updateCheckInProgress = false
                handler.post { onDone() }
            }
        }.start()
    }

    private data class RemoteMeta(
        val etag: String?,
        val lastModified: Long,
        val contentLength: Long
    )

    private fun fetchRemoteMetadata(url: String): RemoteMeta? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 10000
            readTimeout = 10000
            instanceFollowRedirects = true
        }

        return try {
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(logTag, "HEAD failed with code=$code")
                null
            } else {
                RemoteMeta(
                    etag = connection.getHeaderField("ETag"),
                    lastModified = connection.lastModified,
                    contentLength = connection.contentLengthLong
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun shouldDownloadRemote(localFile: File, remote: RemoteMeta): Boolean {
        if (!localFile.exists() || localFile.length() <= 0) return true

        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val oldEtag = prefs.getString(keyRemoteEtag, null)
        val oldLastModified = prefs.getLong(keyRemoteLastModified, -1L)
        val oldLength = prefs.getLong(keyRemoteLength, -1L)

        if (!remote.etag.isNullOrEmpty() && remote.etag != oldEtag) return true
        if (remote.lastModified > 0 && remote.lastModified != oldLastModified) return true
        if (remote.contentLength > 0 && remote.contentLength != oldLength) return true

        return false
    }

    private fun saveRemoteMetadata(remote: RemoteMeta) {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(keyRemoteEtag, remote.etag)
            .putLong(keyRemoteLastModified, remote.lastModified)
            .putLong(keyRemoteLength, remote.contentLength)
            .apply()
    }

    private fun downloadRemoteVideo(url: String, targetFile: File) {
        if (!downloadDir.exists()) {
            downloadDir.mkdirs()
        }

        val tempFile = File(downloadDir, "$cachedVideoName.tmp")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
        }

        try {
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GET failed with code=$code")
            }

            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { out ->
                    input.copyTo(out)
                    out.flush()
                }
            }

            if (tempFile.length() <= 0) {
                throw IllegalStateException("Downloaded file is empty")
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                throw IllegalStateException("Failed to replace cached file")
            }
        } finally {
            connection.disconnect()
            if (tempFile.exists() && tempFile.name.endsWith(".tmp")) {
                tempFile.delete()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacksAndMessages(null)
        if (isPlayerInitialized) {
            player.release()
            isPlayerInitialized = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
    }
}
