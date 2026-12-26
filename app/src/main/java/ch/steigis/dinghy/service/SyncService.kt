package ch.steigis.dinghy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import ch.steigis.dinghy.R
import ch.steigis.dinghy.engine.EngineState
import ch.steigis.dinghy.engine.SyncEngine
import ch.steigis.dinghy.settings.Settings
import ch.steigis.dinghy.ui.MainActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the Syncthing node alive.
 *
 * The foreground service type is `specialUse`, deliberately not `dataSync`:
 * since Android 15, `dataSync` services are capped at six hours per day, which
 * a sync daemon would hit. `specialUse` carries no such cap.
 *
 * Syncthing runs in this process rather than as a child process, which is what
 * keeps it clear of Android 12's restrictions on spawning child processes.
 */
class SyncService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        offerNotifier.createChannel()

        // Only while running: the offers read empty when the engine stops,
        // which is not every offer having been accepted.
        lifecycleScope.launch {
            combine(SyncEngine.state, SyncEngine.offers) { state, offers -> state to offers }
                .filter { (state, _) -> state is EngineState.Running }
                .map { (_, offers) -> offers }
                .distinctUntilChanged()
                .collectLatest { offerNotifier.update(it) }
        }

        lifecycleScope.launch {
            SyncEngine.state.collectLatest { state ->
                if (isForegroundStarted) {
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
                }
            }
        }

        // The engine pauses the peers itself when the run conditions are not
        // met; what is left for here is saying so, and the multicast lock.
        lifecycleScope.launch {
            SyncEngine.syncAllowed.collectLatest { allowed ->
                blockedBy = allowed
                if (isForegroundStarted) {
                    notificationManager.notify(
                        NOTIFICATION_ID,
                        buildNotification(SyncEngine.state.value),
                    )
                }
            }
        }

        // No point keeping the radio unfiltered when no peer is allowed to talk.
        lifecycleScope.launch {
            combine(SyncEngine.state, SyncEngine.syncAllowed) { state, allowed ->
                state is EngineState.Running && allowed == SyncAllowed.Yes
            }
                .distinctUntilChanged()
                .collectLatest { discoveryLock.setHeld(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent?.action == ACTION_STOP || intent?.action == ACTION_STOP_FROM_NOTIFICATION) {
            Log.i(TAG, "stop requested")
            // The app and the tile record this before they send ACTION_STOP.
            // The notification comes straight here, and has to stick as well.
            if (intent.action == ACTION_STOP_FROM_NOTIFICATION) Settings(this).syncEnabled = false
            discoveryLock.setHeld(false)
            lifecycleScope.launch {
                SyncEngine.stop()
                // With the ID: a Start that arrived meanwhile keeps the service.
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        startForegroundCompat(buildNotification(SyncEngine.state.value))
        lifecycleScope.launch { SyncEngine.start(applicationContext) }

        // Restart if the process is killed: the point of this service is to
        // keep syncing without the user reopening the app.
        return START_STICKY
    }

    override fun onDestroy() {
        discoveryLock.setHeld(false)
        // The engine deliberately outlives a bare unbind but not the service:
        // if the service is going away, the node should stop cleanly so the
        // database lock is released.
        // Not in lifecycleScope, which the next line cancels.
        SyncEngine.stopLater()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private var isForegroundStarted = false
    private var blockedBy: SyncAllowed = SyncAllowed.Yes

    /** Without this, peers on the same Wi-Fi are never discovered. */
    private val discoveryLock by lazy { DiscoveryLock(this) }

    private val offerNotifier by lazy { OfferNotifier(this) }

    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        isForegroundStarted = true
    }

    private fun buildNotification(state: EngineState): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncService::class.java).setAction(ACTION_STOP_FROM_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val blocked = blockedBy
        val text = if (blocked != SyncAllowed.Yes) {
            when (blocked) {
                SyncAllowed.MeteredNetwork -> getString(R.string.status_paused_metered)
                SyncAllowed.NotCharging -> getString(R.string.status_paused_charging)
                SyncAllowed.NoNetwork -> getString(R.string.status_no_network)
                SyncAllowed.Yes -> ""
            }
        } else when (state) {
            is EngineState.Stopped -> getString(R.string.status_stopped)
            is EngineState.Loading -> getString(R.string.status_loading)
            is EngineState.Starting -> getString(R.string.status_starting)
            is EngineState.Failed -> getString(R.string.status_failed, state.message)
            is EngineState.Running ->
                resources.getQuantityString(
                    R.plurals.status_connected,
                    state.connectedPeers,
                    state.connectedPeers,
                    state.totalPeers,
                )
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_dinghy_mono)
            .setContentIntent(open)
            .addAction(0, getString(R.string.action_stop), stop)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_sync),
            // Low: the notification exists because the platform requires one for
            // a foreground service, not because it is worth interrupting anyone.
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "SyncService"
        private const val CHANNEL_ID = "sync"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "ch.steigis.dinghy.STOP"
        private const val ACTION_STOP_FROM_NOTIFICATION = "ch.steigis.dinghy.STOP_FROM_NOTIFICATION"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SyncService::class.java))
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SyncService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
