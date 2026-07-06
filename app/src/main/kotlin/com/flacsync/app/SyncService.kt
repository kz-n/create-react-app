package com.flacsync.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import com.flacsync.core.FileTransfer
import com.flacsync.core.IncomingFile
import com.flacsync.core.Msg
import com.flacsync.core.PeerConnection
import com.flacsync.core.SyncScheduler
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Foreground service that owns the whole sync session: network discovery,
 * the peer connection, file transfers, and the synchronised player.
 */
class SyncService : Service(), PlayerEngine.Listener {

    // ---------------------------------------------------------------- state

    enum class ConnState { SEARCHING, CONNECTED }
    enum class PlayState { NO_TRACK, TRANSFERRING, READY, PLAYING, PAUSED }

    data class UiState(
        val connState: ConnState = ConnState.SEARCHING,
        val peerName: String? = null,
        val isMaster: Boolean = false,
        val clockSynced: Boolean = false,
        val offsetMs: Double = 0.0,
        val rttMs: Double = 0.0,
        val playState: PlayState = PlayState.NO_TRACK,
        val trackName: String? = null,
        val transferProgress: Int = 0, // percent
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val driftMs: Long = 0,
        val outputName: String = "",
        val outputLatencyMs: Long = 0,
        val statusLine: String = "Searching for the other device…",
    )

    interface StateListener {
        fun onState(state: UiState)
    }

    @Volatile
    var state = UiState()
        private set

    private var stateListener: StateListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------ plumbing

    inner class LocalBinder : Binder() {
        val service: SyncService get() = this@SyncService
    }

    private val binder = LocalBinder()
    private lateinit var player: PlayerEngine
    private lateinit var latencyStore: LatencyStore
    private lateinit var audioManager: AudioManager
    private var nsd: NsdHelper? = null
    private var serverSocket: ServerSocket? = null
    private var connection: PeerConnection? = null
    private var connectionSocket: Socket? = null
    private val connecting = AtomicBoolean(false)
    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "flacsync-io").apply { isDaemon = true }
    }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Track library: transferId -> local file. Both sides know each id.
    // Touched from the main, reader and IO threads.
    private val tracks = java.util.concurrent.ConcurrentHashMap<Long, File>()

    @Volatile
    private var currentTrackId: Long = -1

    @Volatile
    private var currentTrackName: String? = null

    @Volatile
    private var incoming: IncomingFile? = null
    private var pausedPositionMs = 0L

    private fun nowMicros() = SystemClock.elapsedRealtimeNanos() / 1000

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refreshOutput()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refreshOutput()
    }

    // ----------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        latencyStore = LatencyStore(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        player = PlayerEngine(this).also { it.listener = this }

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("flacsync-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "flacsync").apply {
            setReferenceCounted(false)
            acquire()
        }

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)

        startNetworking()
        refreshOutput()
        startForeground(NOTIFICATION_ID, buildNotification("Searching for the other device…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        nsd?.stop()
        connection?.close("service destroyed")
        runCatching { serverSocket?.close() }
        player.release()
        multicastLock?.release()
        wifiLock?.release()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    fun setStateListener(l: StateListener?) {
        stateListener = l
        l?.onState(state)
    }

    // ---------------------------------------------------------- networking

    private fun startNetworking() {
        ioExecutor.execute {
            try {
                val server = ServerSocket(0)
                serverSocket = server
                val name = "FlacSync-${Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "")}-${Random.nextInt(1000, 9999)}"
                mainHandler.post {
                    nsd = NsdHelper(this, name, ::onPeerFound).also { it.start(server.localPort) }
                }
                while (!server.isClosed) {
                    val socket = server.accept()
                    adoptSocket(socket, isClockMaster = true)
                }
            } catch (e: IOException) {
                if (serverSocket?.isClosed != true) Log.e(TAG, "Server socket failed", e)
            }
        }
    }

    private fun onPeerFound(host: InetAddress, port: Int, peerServiceName: String) {
        if (connection?.isClosed == false) return
        val helper = nsd ?: return
        if (!helper.shouldInitiateConnectionTo(peerServiceName)) return // they will dial us
        if (!connecting.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                Log.i(TAG, "Dialling $host:$port")
                val socket = Socket(host, port)
                adoptSocket(socket, isClockMaster = false)
            } catch (e: IOException) {
                Log.w(TAG, "Connect failed: ${e.message}")
            } finally {
                connecting.set(false)
            }
        }
    }

    private fun adoptSocket(socket: Socket, isClockMaster: Boolean) {
        val existing = connection
        if (existing != null && !existing.isClosed) {
            Log.i(TAG, "Already connected; rejecting extra connection")
            runCatching { socket.close() }
            return
        }
        socket.tcpNoDelay = true
        val conn = PeerConnection(
            socket.getInputStream(), socket.getOutputStream(),
            isClockMaster = isClockMaster,
            deviceName = Build.MODEL,
            nowMicros = ::nowMicros,
        )
        connection = conn
        connectionSocket = socket
        conn.start(connectionListener)
        updateState {
            it.copy(
                connState = ConnState.CONNECTED,
                isMaster = isClockMaster,
                clockSynced = isClockMaster,
                statusLine = "Connected — syncing clocks…",
            )
        }
    }

    private val connectionListener = object : PeerConnection.Listener {
        override fun onHello(peerName: String) {
            updateState { it.copy(peerName = peerName, statusLine = "Connected to $peerName") }
        }

        override fun onClockSyncUpdated(offsetMicros: Long, rttMicros: Long) {
            updateState {
                it.copy(
                    clockSynced = connection?.isClockSynced() == true,
                    offsetMs = offsetMicros / 1000.0,
                    rttMs = rttMicros / 1000.0,
                )
            }
        }

        override fun onFileOffer(offer: Msg.FileOffer) {
            mainHandler.post { acceptOffer(offer) }
        }

        override fun onFileAccept(transferId: Long) {
            val file = tracks[transferId] ?: return
            ioExecutor.execute { streamFileToPeer(transferId, file) }
        }

        override fun onFileChunk(chunk: Msg.FileChunk) {
            val inc = incoming ?: return
            try {
                inc.onChunk(chunk.data)
                val pct = if (inc.expectedSize == 0L) 100
                else (inc.bytesReceived * 100 / inc.expectedSize).toInt()
                if (pct != state.transferProgress) {
                    updateState { it.copy(transferProgress = pct) }
                }
            } catch (e: IOException) {
                failTransfer(e)
            }
        }

        override fun onFileDone(transferId: Long) {
            val inc = incoming ?: return
            try {
                inc.finish()
                incoming = null
                val file = File(receivedDir(), "$transferId.flac")
                tracks[transferId] = file
                currentTrackId = transferId
                connection?.send(Msg.FileReady(transferId))
                mainHandler.post {
                    updateState {
                        it.copy(playState = PlayState.READY, transferProgress = 100,
                            statusLine = "“${state.trackName}” ready — press play")
                    }
                }
            } catch (e: IOException) {
                failTransfer(e)
            }
        }

        override fun onFileReady(transferId: Long) {
            // Peer verified our file; both sides can now play.
            mainHandler.post {
                updateState { it.copy(playState = PlayState.READY, statusLine = "Both devices ready — press play") }
            }
        }

        override fun onPlay(msg: Msg.Play) {
            mainHandler.post { startScheduledPlayback(msg.trackId, msg.positionMs, msg.masterStartMicros) }
        }

        override fun onPause(positionMs: Long) {
            mainHandler.post {
                pausedPositionMs = positionMs
                player.pause()
                player.seekPaused(positionMs)
                updateState { it.copy(playState = PlayState.PAUSED, positionMs = positionMs, statusLine = "Paused") }
            }
        }

        override fun onStop() {
            mainHandler.post {
                player.stop()
                updateState { it.copy(playState = if (currentTrackId >= 0) PlayState.READY else PlayState.NO_TRACK) }
            }
        }

        override fun onError(message: String) {
            mainHandler.post {
                incoming?.abort()
                incoming = null
                updateState { it.copy(statusLine = "Peer error: $message") }
            }
        }

        override fun onDisconnected(reason: String) {
            mainHandler.post {
                player.pause()
                connection = null
                runCatching { connectionSocket?.close() }
                // onServiceFound only fires once per appearance, so kick
                // discovery again to find the peer for a reconnect.
                nsd?.restartDiscovery()
                updateState {
                    it.copy(
                        connState = ConnState.SEARCHING, peerName = null, clockSynced = false,
                        playState = if (currentTrackId >= 0) PlayState.READY else PlayState.NO_TRACK,
                        statusLine = "Disconnected ($reason) — searching…",
                    )
                }
            }
        }
    }

    // ------------------------------------------------------- file handling

    /** Called from the UI when the user picked a FLAC via the document picker. */
    fun sendFile(uri: Uri) {
        val conn = connection
        if (conn == null || conn.isClosed) {
            updateState { it.copy(statusLine = "Not connected yet — wait for the other device") }
            return
        }
        updateState { it.copy(playState = PlayState.TRANSFERRING, transferProgress = 0, statusLine = "Preparing file…") }
        ioExecutor.execute {
            try {
                val name = queryDisplayName(uri) ?: "track.flac"
                val transferId = Random.nextLong(1, Long.MAX_VALUE)
                val local = File(sentDir(), "$transferId.flac")
                contentResolver.openInputStream(uri)!!.use { input ->
                    FileOutputStream(local).use { input.copyTo(it) }
                }
                val sha = local.inputStream().use { FileTransfer.sha256(it) }
                tracks[transferId] = local
                mainHandler.post {
                    currentTrackId = transferId
                    currentTrackName = name
                    player.stop()
                    updateState {
                        it.copy(trackName = name, positionMs = 0, durationMs = 0,
                            statusLine = "Sending “$name”…")
                    }
                }
                conn.send(Msg.FileOffer(transferId, name, local.length(), sha))
            } catch (e: Exception) {
                Log.e(TAG, "sendFile failed", e)
                mainHandler.post {
                    updateState { it.copy(playState = PlayState.NO_TRACK, statusLine = "Could not read file: ${e.message}") }
                }
            }
        }
    }

    private fun acceptOffer(offer: Msg.FileOffer) {
        incoming?.abort()
        player.stop()
        val file = File(receivedDir(), "${offer.transferId}.flac")
        incoming = IncomingFile(offer.transferId, offer.fileName, offer.sizeBytes, offer.sha256, FileOutputStream(file))
        currentTrackId = offer.transferId
        currentTrackName = offer.fileName
        pausedPositionMs = 0
        updateState {
            it.copy(playState = PlayState.TRANSFERRING, trackName = offer.fileName,
                transferProgress = 0, positionMs = 0, durationMs = 0,
                statusLine = "Receiving “${offer.fileName}”…")
        }
        connection?.send(Msg.FileAccept(offer.transferId))
    }

    private fun streamFileToPeer(transferId: Long, file: File) {
        val conn = connection ?: return
        try {
            file.inputStream().use { input ->
                FileTransfer.sendChunks(transferId, input, conn::send) { sent ->
                    val pct = (sent * 100 / file.length().coerceAtLeast(1)).toInt()
                    if (pct != state.transferProgress) updateState { it.copy(transferProgress = pct) }
                }
            }
            mainHandler.post { updateState { it.copy(statusLine = "Waiting for verification…") } }
        } catch (e: IOException) {
            Log.e(TAG, "streamFileToPeer failed", e)
            conn.send(Msg.Error("send failed: ${e.message}"))
        }
    }

    private fun failTransfer(e: IOException) {
        Log.e(TAG, "Transfer failed", e)
        incoming?.abort()
        incoming = null
        connection?.send(Msg.Error(e.message ?: "transfer failed"))
        mainHandler.post {
            updateState { it.copy(playState = PlayState.NO_TRACK, trackName = null, statusLine = "Transfer failed: ${e.message}") }
        }
    }

    // ------------------------------------------------------------ playback

    /** Local user pressed play (or resumed after pause / dragged the seekbar). */
    fun requestPlay(fromPositionMs: Long = pausedPositionMs) {
        val conn = connection ?: return
        if (currentTrackId < 0 || tracks[currentTrackId] == null) return
        if (!conn.isClockSynced()) {
            updateState { it.copy(statusLine = "Clocks still syncing — try again in a second") }
            return
        }
        val offset = conn.offsetMicros() ?: return
        val masterStart = SyncScheduler.scheduleStartMasterMicros(nowMicros(), offset)
        conn.send(Msg.Play(currentTrackId, fromPositionMs, masterStart))
        startScheduledPlayback(currentTrackId, fromPositionMs, masterStart)
    }

    fun requestPause() {
        val pos = player.currentPositionMs()
        pausedPositionMs = pos
        connection?.send(Msg.Pause(pos))
        player.pause()
        updateState { it.copy(playState = PlayState.PAUSED, positionMs = pos, statusLine = "Paused") }
    }

    fun requestSeek(positionMs: Long) {
        if (state.playState == PlayState.PLAYING) {
            requestPlay(positionMs)
        } else if (state.playState == PlayState.PAUSED || state.playState == PlayState.READY) {
            pausedPositionMs = positionMs
            connection?.send(Msg.Pause(positionMs))
            player.seekPaused(positionMs)
            updateState { it.copy(positionMs = positionMs) }
        }
    }

    private fun startScheduledPlayback(trackId: Long, positionMs: Long, masterStartMicros: Long) {
        val conn = connection ?: return
        val file = tracks[trackId]
        if (file == null || !file.exists()) {
            conn.send(Msg.Error("track $trackId missing on ${Build.MODEL}"))
            return
        }
        val offset = conn.offsetMicros() ?: 0L
        val output = latencyStore.currentOutput()
        val latency = latencyStore.latencyMsFor(output)
        currentTrackId = trackId
        player.schedulePlay(file, positionMs, masterStartMicros, offset, latency)
        updateState {
            it.copy(playState = PlayState.PLAYING, positionMs = positionMs,
                statusLine = "Playing in sync")
        }
        updateNotification("Playing “${currentTrackName ?: "track"}” in sync")
    }

    // -------------------------------------------------------- output/latency

    fun setOutputLatencyMs(latencyMs: Long) {
        val output = latencyStore.currentOutput()
        latencyStore.setLatencyMs(output, latencyMs)
        player.updateOutputLatency(latencyMs)
        updateState { it.copy(outputLatencyMs = latencyMs) }
    }

    private fun refreshOutput() {
        val output = latencyStore.currentOutput()
        val latency = latencyStore.latencyMsFor(output)
        player.updateOutputLatency(latency)
        updateState { it.copy(outputName = output.displayName, outputLatencyMs = latency) }
    }

    // ------------------------------------------------------ player callbacks

    override fun onPlaybackTick(positionMs: Long, durationMs: Long, isPlaying: Boolean, lastDriftMs: Long) {
        updateState { it.copy(positionMs = positionMs, durationMs = durationMs, driftMs = lastDriftMs) }
    }

    override fun onTrackEnded() {
        pausedPositionMs = 0
        updateState { it.copy(playState = PlayState.READY, positionMs = 0, statusLine = "Track finished") }
    }

    // -------------------------------------------------------------- helpers

    private fun queryDisplayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun receivedDir(): File = File(cacheDir, "received").apply { mkdirs() }
    private fun sentDir(): File = File(cacheDir, "sent").apply { mkdirs() }

    private fun updateState(transform: (UiState) -> UiState) {
        val runOnMain = Runnable {
            state = transform(state)
            stateListener?.onState(state)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) runOnMain.run() else mainHandler.post(runOnMain)
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Sync playback", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("FlacSync")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "FlacSyncService"
        private const val CHANNEL_ID = "sync"
        private const val NOTIFICATION_ID = 1
    }
}
