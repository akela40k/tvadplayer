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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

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
    private var usingUsbSource = false

    private val handler = Handler(Looper.getMainLooper())

    private val rotations = listOf(0f, 180f)
    private var rotationState = 0

    private val prefsName = "player_settings"
    private val keyRotation = "rotation_state"

    // Remote cache settings
    private val remotePlaylistUrl = "https://pics.kardos.ru/playlist.m4u"
    private val downloadDir = File("/storage/emulated/0/Download")
    private val remotePlaylistCacheDir = File(downloadDir, "tvad_playlist_cache")
    private val keyRemotePlaylistHash = "remote_playlist_hash"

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
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
            if (!batteryOptRequestInFlight) {
                batteryOptRequestInFlight = true
                requestIgnoreBatteryOptimizations()
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            if (!allFilesRequestInFlight) {
                allFilesRequestInFlight = true
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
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
        refreshPlaylistAndStartPlayback()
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

    private fun refreshPlaylistAndStartPlayback() {
        refreshPlaylistFromCurrentSources()
        if (usingUsbSource) {
            if (videoFiles.isEmpty()) {
                Log.i(logTag, "No local videos found on USB")
                return
            }
            currentVideoIndex = 0
            playCurrentVideo()
            return
        }

        maybeUpdateRemotePlaylist {
            refreshPlaylistFromCurrentSources()
            if (videoFiles.isEmpty()) {
                Log.i(logTag, "No cached videos found in Download")
                return@maybeUpdateRemotePlaylist
            }
            currentVideoIndex = 0
            playCurrentVideo()
        }
    }

    private fun refreshPlaylistFromCurrentSources() {
        val usbDevice = findUsbDevice()
        if (usbDevice != null) {
            val videoFolder = findVideoFolder(usbDevice)
            val searchDir = videoFolder ?: usbDevice
            val usbVideos = findVideoFiles(searchDir)
            if (usbVideos.isNotEmpty()) {
                usingUsbSource = true
                videoFiles = usbVideos
                Log.i(logTag, "Using USB source: ${searchDir.absolutePath}; files=${usbVideos.size}")
                return
            }
        }

        usingUsbSource = false
        val downloadVideos = loadCachedRemotePlaylistFiles()
        videoFiles = downloadVideos
        Log.i(logTag, "Using Download cache source: ${remotePlaylistCacheDir.absolutePath}; files=${downloadVideos.size}")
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

    private fun loadCachedRemotePlaylistFiles(): List<File> {
        if (!remotePlaylistCacheDir.exists() || !remotePlaylistCacheDir.isDirectory) return emptyList()

        return remotePlaylistCacheDir.listFiles()
            ?.filter { it.isFile && it.length() > 0 }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    private fun playlistCacheFileForEntry(index: Int, entryUrl: String): File {
        val parsed = URL(entryUrl)
        val rawName = parsed.path.substringAfterLast('/').ifBlank { "video" }
        val baseName = rawName.substringBeforeLast('.', rawName).ifBlank { "video" }
        val ext = rawName.substringAfterLast('.', "mp4").lowercase(Locale.US)
        val safeBase = baseName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val hash = hashText(entryUrl).take(8)
        val fileName = String.format(Locale.US, "%02d_%s_%s.%s", index + 1, safeBase, hash, ext)
        return File(remotePlaylistCacheDir, fileName)
    }

    private fun hashText(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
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
        handler.postDelayed({
            refreshPlaylistFromCurrentSources()
            if (usingUsbSource) {
                if (videoFiles.isNotEmpty()) {
                    if (currentVideoIndex >= videoFiles.size) {
                        currentVideoIndex = 0
                    }
                    playCurrentVideo()
                } else {
                    Log.i(logTag, "No videos after USB refresh")
                }
                return@postDelayed
            }

            maybeUpdateRemotePlaylist {
                refreshPlaylistFromCurrentSources()
                if (videoFiles.isNotEmpty()) {
                    if (currentVideoIndex >= videoFiles.size) {
                        currentVideoIndex = 0
                    }
                    playCurrentVideo()
                } else {
                    Log.i(logTag, "No videos after remote refresh")
                }
            }
        }, 1000)
    }

    private fun maybeUpdateRemotePlaylist(onDone: () -> Unit) {
        if (updateCheckInProgress) {
            onDone()
            return
        }

        updateCheckInProgress = true
        Thread {
            var updated = false
            try {
                val remoteEntries = fetchRemotePlaylistEntries(remotePlaylistUrl)
                if (remoteEntries.isNullOrEmpty()) {
                    Log.w(logTag, "Remote playlist fetch failed or returned no items, keeping existing cache")
                } else {
                    val playlistHash = hashText(remoteEntries.joinToString("\n"))
                    val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    val oldHash = prefs.getString(keyRemotePlaylistHash, null)
                    val expectedFiles = remoteEntries.mapIndexed { index, entry ->
                        playlistCacheFileForEntry(index, entry)
                    }
                    val cacheComplete = expectedFiles.all { it.exists() && it.length() > 0 }

                    if (playlistHash != oldHash || !cacheComplete) {
                        syncRemotePlaylistCache(remoteEntries, expectedFiles)
                        prefs.edit().putString(keyRemotePlaylistHash, playlistHash).apply()
                        Log.i(logTag, "Remote playlist cache updated; items=${remoteEntries.size}")
                        updated = true
                    } else {
                        Log.i(logTag, "Remote playlist is not newer")
                    }
                }
            } catch (e: Exception) {
                Log.e(logTag, "Remote playlist update failed", e)
            } finally {
                updateCheckInProgress = false
                if (!updated) {
                    Log.i(logTag, "Using existing remote cache without changes")
                }
                handler.post { onDone() }
            }
        }.start()
    }

    private fun fetchRemotePlaylistEntries(url: String): List<String>? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "text/plain, */*")
            setRequestProperty("User-Agent", "tvadplayer/1.0")
            setRequestProperty("Connection", "close")
            useCaches = false
        }

        try {
            val entries = mutableListOf<String>()
            val stream = try {
                connection.connect()
                connection.inputStream
            } catch (e: Exception) {
                Log.e(logTag, "Playlist fetch failed before reading body", e)
                return null
            }

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                reader.lineSequence().forEach { rawLine ->
                    val line = rawLine.trim()
                    if (line.isNotEmpty() && !line.startsWith("#")) {
                        try {
                            val resolved = URL(URL(url), line).toString()
                            entries.add(resolved)
                        } catch (e: Exception) {
                            Log.w(logTag, "Skip invalid playlist entry: $line", e)
                        }
                    }
                }
            }
            return entries
        } finally {
            connection.disconnect()
        }
    }

    private fun syncRemotePlaylistCache(entries: List<String>, expectedFiles: List<File>) {
        if (!remotePlaylistCacheDir.exists()) {
            remotePlaylistCacheDir.mkdirs()
        }

        entries.forEachIndexed { index, entryUrl ->
            val targetFile = expectedFiles[index]
            if (targetFile.exists() && targetFile.length() > 0) {
                return@forEachIndexed
            }
            downloadRemotePlaylistItem(entryUrl, targetFile)
        }

        val expectedNames = expectedFiles.map { it.name }.toSet()
        remotePlaylistCacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in expectedNames) {
                file.delete()
            }
        }
    }

    private fun downloadRemotePlaylistItem(url: String, targetFile: File) {
        if (!remotePlaylistCacheDir.exists()) {
            remotePlaylistCacheDir.mkdirs()
        }

        val tempFile = File(remotePlaylistCacheDir, "${targetFile.name}.tmp")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "video/*, */*")
            setRequestProperty("User-Agent", "tvadplayer/1.0")
            setRequestProperty("Connection", "close")
            useCaches = false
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
            if (tempFile.exists()) {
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
