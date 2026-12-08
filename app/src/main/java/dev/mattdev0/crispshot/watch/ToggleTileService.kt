package dev.mattdev0.crispshot.watch

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import dev.mattdev0.crispshot.App
import dev.mattdev0.crispshot.R
import dev.mattdev0.crispshot.ui.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Quick Settings tile mirroring and toggling Auto-HD. */
class ToggleTileService : TileService() {
    private val tileScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, t ->
            // An uncaught error would otherwise crash the app from the Quick Settings panel.
            Log.e(App.LOG_TAG, "tile failed", t)
        },
    )

    override fun onStartListening() {
        super.onStartListening()
        tileScope.launch {
            val app = application as App
            val enabled = app.settings.isEnabled()
            if (enabled && !ScreenshotJob.isScheduled(this@ToggleTileService)) {
                ScreenshotJob.schedule(this@ToggleTileService)
            }
            applyTileState(enabled)
        }
    }

    override fun onClick() {
        super.onClick()
        tileScope.launch {
            val app = application as App
            val next = !app.settings.isEnabled()
            if (next && !Environment.isExternalStorageManager()) {
                // Auto-HD can't work without all-files access: open the app, which links to the setting.
                if (isLocked) unlockAndRun { openApp() } else openApp()
                return@launch
            }
            app.settings.setEnabled(next)
            if (next) {
                ScreenshotJob.schedule(this@ToggleTileService)
            } else {
                ScreenshotJob.cancel(this@ToggleTileService)
            }
            applyTileState(next)
        }
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    private fun applyTileState(enabled: Boolean) {
        val tile = qsTile ?: return
        val working = enabled && Environment.isExternalStorageManager()
        tile.label = getString(R.string.tile_label)
        tile.subtitle = getString(
            when {
                working -> R.string.tile_on
                enabled -> R.string.tile_needs_access
                else -> R.string.tile_off
            },
        )
        tile.state = if (working) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    // The Intent overload is only used below Android 14, where the PendingIntent one doesn't exist.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, ToggleTileService::class.java),
                )
            }
        }
    }
}
