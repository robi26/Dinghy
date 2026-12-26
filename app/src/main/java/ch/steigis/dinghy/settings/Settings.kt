package ch.steigis.dinghy.settings

import android.content.Context

/**
 * Small synchronous preference store. Deliberately not DataStore: [Settings] is
 * read from a broadcast receiver, where there is no scope to suspend in.
 */
class Settings(context: Context) {
    internal val prefs: android.content.SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Whether to start syncing on boot. */
    var autoStart: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START, value).apply()

    /**
     * Whether syncing should be running. Set false only by an explicit Stop, so
     * that opening the app or rebooting resumes syncing but a deliberate stop
     * sticks.
     */
    var syncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()

    /** Sync over metered connections (mobile data, metered hotspots). */
    var syncOnMetered: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ON_METERED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_ON_METERED, value).apply()

    /** Only sync while charging. */
    var syncOnlyWhenCharging: Boolean
        get() = prefs.getBoolean(KEY_ONLY_CHARGING, false)
        set(value) = prefs.edit().putBoolean(KEY_ONLY_CHARGING, value).apply()

    /**
     * Show the file browser as a grid rather than a list.
     *
     * Persisted rather than held in the composition: the browser is pushed
     * afresh for every directory level, so a choice kept in UI state would be
     * forgotten the moment you opened a subfolder.
     */
    var browserGrid: Boolean
        get() = prefs.getBoolean(KEY_BROWSER_GRID, false)
        set(value) = prefs.edit().putBoolean(KEY_BROWSER_GRID, value).apply()

    /** Whether the user has been through onboarding. */
    var onboarded: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDED, value).apply()

    /**
     * Folder offers a notification has been posted for, so that one is posted
     * once per offer rather than on every start. An ID leaves the set when its
     * offer is gone, so a folder offered again later is announced again.
     */
    var notifiedOffers: Set<String>
        // A copy: the set SharedPreferences returns must not be modified.
        get() = prefs.getStringSet(KEY_NOTIFIED_OFFERS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_NOTIFIED_OFFERS, value).apply()

    /**
     * How many photos the library held when it was last read; 0 if never. Kept
     * across restarts to tell an emptied library from one that cannot be read.
     */
    var lastPhotoCount: Int
        get() = prefs.getInt(KEY_LAST_PHOTO_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_PHOTO_COUNT, value).apply()

    companion object {
        const val PREFS_NAME = "dinghy"

        const val KEY_AUTO_START = "auto_start"
        const val KEY_SYNC_ENABLED = "sync_enabled"
        const val KEY_SYNC_ON_METERED = "sync_on_metered"
        const val KEY_ONLY_CHARGING = "only_charging"
        const val KEY_ONBOARDED = "onboarded"
        const val KEY_BROWSER_GRID = "browser_grid"
        const val KEY_NOTIFIED_OFFERS = "notified_offers"
        const val KEY_LAST_PHOTO_COUNT = "last_photo_count"
    }
}
