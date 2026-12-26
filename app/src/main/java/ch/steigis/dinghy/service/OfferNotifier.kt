package ch.steigis.dinghy.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import ch.steigis.dinghy.R
import ch.steigis.dinghy.engine.FolderOffer
import ch.steigis.dinghy.settings.Settings
import ch.steigis.dinghy.ui.MainActivity

/**
 * Posts a notification when a peer offers a folder: the phone's version of
 * Syncthing's "wants to share folder" dialog. Tapping it opens the add-folder
 * screen with the ID filled in.
 *
 * One notification per offer, ever, not one per start: which offers were
 * announced is kept in [Settings.notifiedOffers]. Swiping one away is not
 * remembered as declining it; the offer stays on the Folders tab.
 */
class OfferNotifier(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)
    private val settings = Settings(this.context)

    /**
     * Offers seen since this notifier was created. Only one of these can be
     * withdrawn: an offer announced in an earlier run and not reported yet
     * in this one may just not have been heard from its peer again.
     */
    private val seenThisRun = mutableSetOf<String>()

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.channel_offers),
            // Default, unlike the sync status channel: an offer is something
            // to act on, and nothing syncs until it is.
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        manager.createNotificationChannel(channel)
    }

    /** Called with the engine's current offers whenever they change while it runs. */
    fun update(offers: List<FolderOffer>) {
        val current = offers.associateBy { it.folderId }
        val notified = settings.notifiedOffers

        // Accepted, or withdrawn by the peer: the notification is stale.
        val gone = seenThisRun - current.keys
        gone.forEach { manager.cancel(it, NOTIFICATION_ID) }
        seenThisRun -= gone
        seenThisRun += current.keys

        // An encrypted offer cannot be accepted here, so it is not announced;
        // the Folders tab still lists it with the reason.
        val fresh = current.values.filter { it.folderId !in notified && !it.isEncrypted }
        if (fresh.isNotEmpty() && canNotify()) fresh.forEach(::post)

        // Fresh offers count as announced even if notifications are off: once
        // they are turned on, a backlog of old offers would all go off at once.
        settings.notifiedOffers = (notified - gone) + fresh.map { it.folderId }
    }

    private fun post(offer: FolderOffer) {
        val open = PendingIntent.getActivity(
            context,
            offer.folderId.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OFFERED_FOLDER, offer.folderId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val names = offer.offeredBy.joinToString { it.second }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_dinghy_mono)
            .setContentTitle(context.getString(R.string.offer_notification_title, names))
            .setContentText(
                context.getString(
                    if (offer.existsHere) R.string.offer_notification_text_share else R.string.offer_notification_text,
                    offer.displayName,
                ),
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()
        // Tagged by folder ID, so it can be cancelled once the offer is gone.
        manager.notify(offer.folderId, NOTIFICATION_ID, notification)
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val CHANNEL_ID = "offers"
        const val NOTIFICATION_ID = 2
    }
}
