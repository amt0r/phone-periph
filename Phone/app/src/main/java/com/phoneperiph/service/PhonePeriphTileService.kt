package com.phoneperiph.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.phoneperiph.R
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.session.SessionState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

data class TileUiState(
    val active: Boolean,
    val subtitle: String,
)

fun resolveTileUiState(status: LinkServiceStatus): TileUiState {
    if (!status.running) {
        return TileUiState(active = false, subtitle = "Off")
    }
    return when (val sess = status.sessionState) {
        is SessionState.Authenticated -> TileUiState(
            active = true,
            subtitle = sess.peerName.ifBlank { "Connected" }
        )
        else -> when {
            status.connectionMode.startsWith("Unpaired") -> TileUiState(active = true, subtitle = "Scan QR")
            status.connectionMode.startsWith("PC busy") -> TileUiState(active = true, subtitle = "PC busy")
            else -> TileUiState(active = true, subtitle = "Connecting...")
        }
    }
}

/**
 * Quick Settings Tile allowing 1-tap connect/disconnect without opening [com.phoneperiph.MainActivity]
 * or creating a task entry in Android Recents.
 */
@AndroidEntryPoint
class PhonePeriphTileService : TileService() {

    @Inject lateinit var statusHolder: LinkServiceStatusHolder
    @Inject lateinit var logBuffer: LogBuffer

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var statusJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        applyTileState(resolveTileUiState(statusHolder.status.value))
    }

    override fun onStartListening() {
        super.onStartListening()
        applyTileState(resolveTileUiState(statusHolder.status.value))
        statusJob?.cancel()
        statusJob = tileScope.launch {
            statusHolder.status.collect { status ->
                applyTileState(resolveTileUiState(status))
            }
        }
    }

    override fun onStopListening() {
        statusJob?.cancel()
        statusJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        statusJob?.cancel()
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val currentlyRunning = statusHolder.status.value.running
        if (!currentlyRunning) {
            val snapshot = LinkService.readQuickStartSnapshot(this)
            val plan = QuickStartPolicy.planTileStart(snapshot)
            logBuffer.i(
                TAG,
                "Quick Settings tile tapped -> mode=${plan.mode} paired=${snapshot.paired} " +
                    "mic=${plan.prewarmMic} phoneAudio=${plan.requestPhoneAudio} locked=$isLocked"
            )
            if (plan.mode == TileLaunchMode.QUICK_START_ACTIVITY) {
                val quickIntent = QuickStartActivity.createTileStartIntent(
                    context = this,
                    needMic = plan.prewarmMic,
                    needPhoneAudio = plan.requestPhoneAudio,
                )
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQ_TILE_QUICK_START,
                    quickIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val launchAction = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startActivityAndCollapse(pendingIntent)
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityAndCollapse(quickIntent)
                    }
                }
                if (isLocked) {
                    unlockAndRun(launchAction)
                } else {
                    launchAction()
                }
            } else {
                val started = startLinkServiceFromTile()
                if (!started) {
                    unlockAndRun {
                        startLinkServiceFromTile()
                    }
                }
            }
            applyTileState(TileUiState(active = true, subtitle = "Connecting..."))
        } else {
            logBuffer.i(TAG, "Quick Settings tile tapped -> stopping LinkService")
            LinkService.markExplicitStop(this)
            stopService(LinkService.createStopIntent(this))
            applyTileState(TileUiState(active = false, subtitle = "Off"))
        }
    }

    private fun startLinkServiceFromTile(): Boolean {
        return try {
            ContextCompat.startForegroundService(
                this,
                LinkService.createStartIntent(this, reason = "qs_tile")
            )
            true
        } catch (t: Throwable) {
            logBuffer.w(TAG, "Tile startForegroundService failed (${t::class.java.simpleName}: ${t.message})")
            false
        }
    }

    private fun applyTileState(ui: TileUiState) {
        val tile = qsTile ?: return
        tile.state = if (ui.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.qs_tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = ui.subtitle
        }
        runCatching { tile.updateTile() }
    }

    companion object {
        private const val TAG = "QsTile"
        private const val REQ_TILE_QUICK_START = 100

        fun requestUpdate(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(
                    appCtx,
                    ComponentName(appCtx, PhonePeriphTileService::class.java)
                )
            }
        }
    }
}
