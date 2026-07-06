package com.flacsync.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.flacsync.app.databinding.ActivityMainBinding
import java.util.Locale

class MainActivity : AppCompatActivity(), SyncService.StateListener {

    private lateinit var binding: ActivityMainBinding
    private var service: SyncService? = null
    private var userIsSeeking = false

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) service?.sendFile(uri)
    }

    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as SyncService.LocalBinder).service
            service?.setStateListener(this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        ContextCompat.startForegroundService(this, Intent(this, SyncService::class.java))

        binding.btnPickFile.setOnClickListener {
            pickFile.launch(arrayOf("audio/flac", "audio/x-flac", "audio/*"))
        }

        binding.btnPlayPause.setOnClickListener {
            val s = service ?: return@setOnClickListener
            when (s.state.playState) {
                SyncService.PlayState.PLAYING -> s.requestPause()
                SyncService.PlayState.READY, SyncService.PlayState.PAUSED -> s.requestPlay()
                else -> Unit
            }
        }

        binding.seekPosition.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.txtPosition.text = formatTime(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                userIsSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                userIsSeeking = false
                service?.requestSeek(sb.progress.toLong())
            }
        })

        binding.seekLatency.max = LatencyStore.MAX_LATENCY_MS.toInt()
        binding.seekLatency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.txtLatencyValue.text = getString(R.string.latency_ms, progress)
                    service?.setOutputLatencyMs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, SyncService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        service?.setStateListener(null)
        runCatching { unbindService(serviceConnection) }
        service = null
        super.onStop()
    }

    // ------------------------------------------------------------ state → UI

    override fun onState(state: SyncService.UiState) {
        runOnUiThread { render(state) }
    }

    private fun render(s: SyncService.UiState) {
        binding.txtStatus.text = s.statusLine

        binding.txtConnection.text = when (s.connState) {
            SyncService.ConnState.SEARCHING -> getString(R.string.searching)
            SyncService.ConnState.CONNECTED ->
                getString(R.string.connected_to, s.peerName ?: "…")
        }

        binding.txtSyncInfo.text = if (s.connState == SyncService.ConnState.CONNECTED) {
            if (s.isMaster) {
                getString(R.string.sync_master)
            } else if (s.clockSynced) {
                String.format(Locale.US, "clock offset %.1f ms · ping %.1f ms", s.offsetMs, s.rttMs)
            } else {
                getString(R.string.sync_in_progress)
            }
        } else ""

        binding.txtTrack.text = s.trackName ?: getString(R.string.no_track)

        val transferring = s.playState == SyncService.PlayState.TRANSFERRING
        binding.progressTransfer.isVisible(transferring)
        binding.progressTransfer.progress = s.transferProgress

        val hasTrack = s.playState in listOf(
            SyncService.PlayState.READY, SyncService.PlayState.PLAYING, SyncService.PlayState.PAUSED,
        )
        binding.btnPlayPause.isEnabled = hasTrack && s.connState == SyncService.ConnState.CONNECTED
        binding.btnPlayPause.text =
            if (s.playState == SyncService.PlayState.PLAYING) getString(R.string.pause)
            else getString(R.string.play)

        binding.seekPosition.isEnabled = hasTrack
        if (s.durationMs > 0) {
            binding.seekPosition.max = s.durationMs.toInt()
            if (!userIsSeeking) binding.seekPosition.progress = s.positionMs.toInt()
        }
        if (!userIsSeeking) binding.txtPosition.text = formatTime(s.positionMs)
        binding.txtDuration.text = formatTime(s.durationMs)

        binding.txtDrift.text =
            if (s.playState == SyncService.PlayState.PLAYING)
                getString(R.string.drift_ms, s.driftMs)
            else ""

        binding.txtOutputDevice.text = getString(R.string.output_via, s.outputName)
        binding.txtLatencyValue.text = getString(R.string.latency_ms, s.outputLatencyMs.toInt())
        if (binding.seekLatency.progress != s.outputLatencyMs.toInt() && !binding.seekLatency.isPressed) {
            binding.seekLatency.progress = s.outputLatencyMs.toInt()
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0)) / 1000
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }
}

private fun android.view.View.isVisible(visible: Boolean) {
    visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
}
