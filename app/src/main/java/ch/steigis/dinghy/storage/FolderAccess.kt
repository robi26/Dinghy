package ch.steigis.dinghy.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/**
 * Access to a directory the user picked, outside Dinghy's own storage.
 *
 * The engine is Syncthing, and Syncthing works on paths: it opens, renames and
 * stats files itself. A tree URI from the system folder picker gives access
 * through the documents API only, so it is used here for choosing a place and
 * nothing else. What actually lets the engine in is one of:
 *
 * - "All files access" (MANAGE_EXTERNAL_STORAGE), Android 11+: every directory
 *   in shared storage.
 * - GrapheneOS Storage Scopes, offered instead of that permission: only the
 *   directories the user adds to the scope.
 * - WRITE_EXTERNAL_STORAGE, Android 10 and older.
 *
 * Which of them is in effect cannot be told from in here: under Storage Scopes
 * the app is made to believe it holds the permission. So [check] needs the
 * permission and then also tries the directory.
 */
object FolderAccess {

    enum class Result {
        /** The directory exists and files can be written to it. */
        OK,

        /**
         * There is no directory at the path. Not created here: the picker
         * only returns directories that exist, so a missing one is a typing
         * mistake, which would otherwise become a new, empty synced folder.
         */
        MISSING,

        /** The storage permission is missing: ask for it, then check again. */
        NEEDS_PERMISSION,

        /**
         * The permission is there (or, under Storage Scopes, appears to be)
         * and the directory still cannot be written.
         */
        DENIED,
    }

    /**
     * Tries the directory the way the engine will use it: list it, and
     * write, rename and delete a file in it.
     *
     * The permission comes first, and on its own it is not trusted. Without
     * it, Android still lets any app create files in Documents/ or Download/
     * and see the ones it made, so the probe would pass while every file
     * other apps put there stayed invisible: a folder that looks synced and
     * is not. Under Storage Scopes the permission reads as granted while
     * only the scoped directories are writable, which is what the probe is
     * for. (A scoped app may also create files in Documents/ unscoped, so a
     * directory there has to be added to the scopes before it is synced;
     * that cannot be detected from in here.)
     *
     * Blocking: call it off the main thread.
     */
    fun check(context: Context, path: String): Result {
        if (!hasBroadAccess(context)) return Result.NEEDS_PERMISSION
        val dir = File(path)
        if (!dir.isDirectory) return Result.MISSING
        val works = try {
            dir.list() != null && probe(dir)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        return if (works) Result.OK else Result.DENIED
    }

    private fun probe(dir: File): Boolean {
        val file = File(dir, ".dinghy-access-check")
        val renamed = File(dir, ".dinghy-access-check~")
        return try {
            file.writeText("")
            file.renameTo(renamed) && renamed.delete()
        } finally {
            file.delete()
            renamed.delete()
        }
    }

    /** Whether the permission that opens shared storage reads as granted. */
    fun hasBroadAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    /** What Android 10 and older ask for instead of a settings screen. */
    const val LEGACY_PERMISSION = android.Manifest.permission.WRITE_EXTERNAL_STORAGE

    /**
     * Dinghy's own "All files access" page. On GrapheneOS the same page offers
     * Storage Scopes instead, which is where single directories are granted.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun settingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null),
        )

    /** The general list, for the few builds without a per-app page. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun fallbackSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)

    /**
     * The filesystem path behind a directory picked with
     * ACTION_OPEN_DOCUMENT_TREE, or null if it is not on this device's own
     * storage (a cloud drive, another app's provider, Dinghy's own folders).
     */
    fun pathOf(context: Context, treeUri: Uri): String? {
        if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        val volume = docId.substringBefore(':', missingDelimiterValue = "")
        val relative = docId.substringAfter(':', missingDelimiterValue = "")
        if (volume.isEmpty()) return null

        val root = when {
            volume.equals("primary", ignoreCase = true) ->
                Environment.getExternalStorageDirectory()

            else -> volumeDirectory(context, volume) ?: File("/storage/$volume")
        }
        return if (relative.isEmpty()) root.absolutePath else File(root, relative).absolutePath
    }

    private fun volumeDirectory(context: Context, uuid: String): File? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val storage = context.getSystemService(StorageManager::class.java) ?: return null
        return storage.storageVolumes
            .firstOrNull { it.uuid.equals(uuid, ignoreCase = true) }
            ?.directory
    }

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
}
