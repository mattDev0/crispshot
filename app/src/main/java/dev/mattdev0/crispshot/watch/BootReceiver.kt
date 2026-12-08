package dev.mattdev0.crispshot.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.mattdev0.crispshot.App
import dev.mattdev0.crispshot.media.BackupPruneWorker
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Reschedules [ScreenshotJob] and daily backup pruning on boot or package replacement, and repairs a
 * screenshot left half-written if the phone switched off or the app was replaced mid-write.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pendingResult = goAsync()
        val app = context.applicationContext as App
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                BackupPruneWorker.schedule(context.applicationContext)
                if (app.settings.isEnabled()) {
                    ScreenshotJob.schedule(context.applicationContext)
                    Log.i(App.LOG_TAG, "boot receiver scheduled job ($action)")
                } else {
                    ScreenshotJob.cancel(context.applicationContext)
                    Log.i(App.LOG_TAG, "boot receiver skipped ($action): Auto-HD disabled")
                }
                app.processor.recoverInterrupted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An uncaught error here would kill the app in the background.
                Log.e(App.LOG_TAG, "boot receiver failed ($action)", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
