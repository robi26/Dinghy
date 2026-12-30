package ch.steigis.dinghy.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.steigis.dinghy.R
import ch.steigis.dinghy.engine.DeviceInfo
import ch.steigis.dinghy.engine.EngineState
import ch.steigis.dinghy.engine.ExistingIgnoresException
import ch.steigis.dinghy.engine.FolderInfo
import ch.steigis.dinghy.engine.FolderOffer
import ch.steigis.dinghy.engine.SyncEngine
import ch.steigis.dinghy.photos.hasFullLibraryAccess
import ch.steigis.dinghy.storage.FolderAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The folder list, built from the same parts as the device list.
 *
 * A row per folder and nothing else. The add-folder form used to sit open at
 * the bottom of the same card, and every folder carried a stack of "share with
 * ABCDEFG" checkboxes underneath it, so the list of folders was the smallest
 * part of the folder list.
 *
 * Tapping a folder still browses it. That is the app's primary action and does
 * not deserve an extra tap, so a folder's settings live behind the browser's
 * app bar rather than behind this row.
 */
@Composable
fun FoldersScreen(
    contentPadding: PaddingValues,
    onOpenFolder: (FolderInfo) -> Unit,
    onAddFolder: () -> Unit,
    onAcceptOffer: (folderId: String) -> Unit,
) {
    val state by SyncEngine.state.collectAsStateWithLifecycle()
    val running = state is EngineState.Running
    val offers by SyncEngine.offers.collectAsStateWithLifecycle()
    var folders by remember { mutableStateOf<List<FolderInfo>>(emptyList()) }

    LaunchedEffect(state) {
        while (true) {
            folders = if (running) SyncEngine.folders() else emptyList()
            delay(PEER_REFRESH_MILLIS)
        }
    }

    TabColumn(contentPadding) {
        // First, because nothing syncs until they are answered.
        if (running && offers.isNotEmpty()) {
            SectionLabel(stringResource(R.string.label_folder_offers))
            Card(modifier = Modifier.fillMaxWidth()) {
                offers.forEachIndexed { index, offer ->
                    if (index > 0) HorizontalDivider()
                    OfferRow(offer, onAcceptOffer)
                }
            }
        }

        SectionLabel(stringResource(R.string.label_synced_folders))
        Card(modifier = Modifier.fillMaxWidth()) {
            if (folders.isEmpty()) {
                EmptyNote(stringResource(R.string.folders_empty))
            } else {
                folders.forEachIndexed { index, folder ->
                    if (index > 0) HorizontalDivider()
                    NavigationRow(
                        iconRes = R.drawable.ic_folder,
                        title = folder.label,
                        subtitle = folder.photoError?.let { photoErrorText(it) } ?: folder.summary(),
                        isError = folder.photoError != null,
                        onClick = { onOpenFolder(folder) },
                    )
                }
            }
        }

        AddCard(
            text = stringResource(R.string.action_add_folder),
            enabled = running,
            onClick = onAddFolder,
        )
    }
}

/**
 * One offered folder. Accepting a new one goes through the add-folder screen,
 * because where it goes and whether it is on-demand are still to be chosen;
 * a folder that exists here already only needs sharing, which needs no screen.
 */
@Composable
private fun OfferRow(offer: FolderOffer, onAcceptOffer: (String) -> Unit) {
    val names = offer.offeredBy.joinToString { it.second }
    NavigationRow(
        iconRes = R.drawable.ic_folder,
        title = offer.displayName,
        subtitle = when {
            offer.isEncrypted -> stringResource(R.string.offer_encrypted, names)
            offer.existsHere -> stringResource(R.string.offer_exists_here, names)
            else -> stringResource(R.string.offer_from, names)
        },
        // An encrypted offer cannot be accepted, so its row does not pretend
        // to be tappable; the subtitle says why.
        onClick = when {
            offer.isEncrypted -> null
            offer.existsHere -> { -> SyncEngine.shareWithOfferingDevices(offer.folderId) }
            else -> { -> onAcceptOffer(offer.folderId) }
        },
        trailing = { if (!offer.isEncrypted && !offer.existsHere) RowChevron() },
    )
}

/** What to tell the user about a photo folder that failed with [error]. */
@Composable
internal fun photoErrorText(error: String): String =
    if (hasFullLibraryAccess(LocalContext.current)) {
        stringResource(R.string.photo_folder_error, error)
    } else {
        stringResource(R.string.photo_folder_error_access)
    }

/** The one line under a folder's name: how it syncs, and how little it stores. */
@Composable
private fun FolderInfo.summary(): String = buildString {
    append(
        if (isSelective) {
            stringResource(R.string.folder_on_demand)
        } else {
            stringResource(R.string.folder_full_sync)
        },
    )
    if (isPaused) append(" · ${stringResource(R.string.folder_paused)}")
    append(
        " · " + pluralStringResource(
            R.plurals.folder_files,
            // Counts this large are not real, but the cast has to be total.
            globalFiles.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            globalFiles,
        ),
    )
    // The point of the app: stored is normally a small fraction of visible.
    append(" · ${formatBytes(localBytes)} of ${formatBytes(globalBytes)}")
}

/** Adding a folder, on a screen of its own rather than under the list. */
@Composable
fun AddFolderScreen(
    contentPadding: PaddingValues,
    onAdded: () -> Unit,
    initialFolderId: String = "",
) {
    var folderId by remember(initialFolderId) { mutableStateOf(initialFolderId) }
    val offers by SyncEngine.offers.collectAsStateWithLifecycle()
    // Null until edited: the offering device's name for the folder, which can
    // still arrive while this screen is open.
    var typedName by remember(initialFolderId) { mutableStateOf<String?>(null) }
    val name = typedName ?: offers.firstOrNull { it.folderId == folderId.trim() }?.label.orEmpty()
    var onDemand by remember { mutableStateOf(true) }
    var photos by remember { mutableStateOf(false) }
    // Off: the folder goes in Dinghy's own storage, under its ID.
    var ownLocation by remember { mutableStateOf(false) }
    var location by remember { mutableStateOf("") }
    // The last try found no access to [location]: the button asks for it.
    var needsStorageAccess by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current

    fun add() {
        val id = folderId.trim()
        val path = location.trim().takeIf { ownLocation && !photos }
        scope.launch {
            if (path != null) {
                val access = withContext(Dispatchers.IO) { FolderAccess.check(context, path) }
                // Only a permission problem is fixed on the settings screen.
                needsStorageAccess = access == FolderAccess.Result.NEEDS_PERMISSION ||
                    access == FolderAccess.Result.DENIED
                if (access != FolderAccess.Result.OK) {
                    message = when (access) {
                        FolderAccess.Result.NEEDS_PERMISSION ->
                            resources.getString(R.string.folder_location_needs_access)

                        FolderAccess.Result.MISSING ->
                            resources.getString(R.string.folder_location_missing, path)

                        else -> resources.getString(R.string.folder_location_denied, path)
                    }
                    return@launch
                }
            }
            message = try {
                if (photos) {
                    SyncEngine.addPhotoFolder(id, name)
                } else {
                    SyncEngine.addFolder(id, onDemand, path, name)
                }
                // A folder a peer offered syncs only once it is shared back;
                // for any other ID there is nobody offering it and this is a
                // no-op.
                SyncEngine.shareWithOfferingDevices(id)
                folderId = ""
                // Back to the list the folder is now in.
                onAdded()
                null
            } catch (e: ExistingIgnoresException) {
                resources.getString(R.string.folder_location_has_ignores, e.path)
            } catch (t: Throwable) {
                t.message ?: t.javaClass.simpleName
            }
        }
    }

    // Choosing a place. The picker's grant is not what the engine uses (it
    // works on paths), so only the path is kept from it.
    val pickDirectory = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = FolderAccess.pathOf(context, uri)
        if (path == null) {
            message = resources.getString(R.string.folder_location_not_local)
        } else {
            location = path
            message = null
            needsStorageAccess = false
        }
    }

    // Android 10 and older: a plain runtime permission.
    val legacyStorageAccess = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) add() else message = resources.getString(R.string.folder_location_needs_access) }

    fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            legacyStorageAccess.launch(FolderAccess.LEGACY_PERMISSION)
            return
        }
        try {
            context.startActivity(FolderAccess.settingsIntent(context))
        } catch (_: android.content.ActivityNotFoundException) {
            context.startActivity(FolderAccess.fallbackSettingsIntent())
        }
    }

    // Whether the whole library can be read, kept current across a trip to the
    // system settings and back.
    var fullAccess by remember { mutableStateOf(hasFullLibraryAccess(context)) }
    var useSettings by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            fullAccess = hasFullLibraryAccess(context)
            // Coming back from the settings with access granted: the warning
            // about not having it is now wrong.
            if (photos && fullAccess) message = null
            // The same for a chosen directory, which can only be told by
            // trying it: under Storage Scopes the permission always reads as
            // granted.
            if (needsStorageAccess && ownLocation && location.isNotBlank()) {
                val path = location.trim()
                scope.launch {
                    val access = withContext(Dispatchers.IO) { FolderAccess.check(context, path) }
                    if (access == FolderAccess.Result.OK) {
                        needsStorageAccess = false
                        message = null
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Partial access ("Select photos") leaves READ_MEDIA_IMAGES denied, which
    // is the outcome we want: a folder holding only the photos picked in that
    // dialog would delete the rest from every device once it synced.
    val photoAccess = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        fullAccess = granted[readImagesPermission()] == true && hasFullLibraryAccess(context)
        if (fullAccess) {
            add()
        } else {
            // Asking again from here reopens the photo picker rather than the
            // allow/limit dialog, so there is no way back to full access from
            // inside the app: the system settings are the only route.
            message = resources.getString(R.string.photo_folder_denied)
            useSettings = true
        }
    }

    TabColumn(contentPadding) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = folderId,
                    onValueChange = { folderId = it; message = null },
                    label = { Text(stringResource(R.string.hint_folder_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.hint_folder_id_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { typedName = it },
                    label = { Text(stringResource(R.string.hint_folder_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = photos,
                        onCheckedChange = { photos = it; message = null },
                    )
                    Column {
                        Text(
                            stringResource(R.string.folder_photos_title),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.folder_photos_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // A photo folder has no directory: its files are the library's.
                if (!photos) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = ownLocation,
                            onCheckedChange = {
                                ownLocation = it
                                message = null
                                needsStorageAccess = false
                                // An existing directory is usually there to be
                                // synced as it is. On-demand would ignore every
                                // file already in it, so it starts off.
                                onDemand = !it
                            },
                        )
                        Column {
                            Text(
                                stringResource(R.string.folder_location_title),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                stringResource(R.string.folder_location_help),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (ownLocation) {
                        OutlinedTextField(
                            value = location,
                            onValueChange = {
                                location = it
                                message = null
                                needsStorageAccess = false
                            },
                            label = { Text(stringResource(R.string.hint_folder_location)) },
                            placeholder = { Text("/storage/emulated/0/Documents") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(onClick = { pickDirectory.launch(null) }) {
                            Text(stringResource(R.string.action_choose_location))
                        }
                    }
                }
                // A photo folder has nothing to fetch on demand: it sends the
                // library and never receives anything.
                if (!photos) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = onDemand, onCheckedChange = { onDemand = it })
                        Column {
                            Text(
                                stringResource(R.string.folder_on_demand_title),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                stringResource(R.string.folder_on_demand_help),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Button(
                    enabled = folderId.isNotBlank() &&
                        (photos || !ownLocation || location.isNotBlank()),
                    onClick = {
                        when {
                            !photos && needsStorageAccess -> requestStorageAccess()
                            !photos || fullAccess -> add()
                            useSettings -> context.startActivity(appSettings(context.packageName))
                            else -> photoAccess.launch(photoPermissions())
                        }
                    },
                ) {
                    Text(
                        when {
                            !photos && needsStorageAccess ->
                                stringResource(R.string.action_grant_storage_access)

                            !photos -> stringResource(R.string.action_add_folder_button)
                            useSettings && !fullAccess ->
                                stringResource(R.string.action_photo_settings)

                            else -> stringResource(R.string.action_add_photo_folder_button)
                        },
                    )
                }
            }
        }
    }
}

/**
 * One folder's settings. Sharing is the load-bearing part: a folder shared with
 * nobody will never receive an index, so it is not optional polish.
 */
@Composable
fun FolderSettingsScreen(
    folderId: String,
    contentPadding: PaddingValues,
    onRenamed: (name: String) -> Unit,
    onRemoved: () -> Unit,
) {
    // Null until edited, so the field follows the folder's current name.
    var typedName by remember(folderId) { mutableStateOf<String?>(null) }
    var devices by remember(folderId) { mutableStateOf<List<DeviceInfo>>(emptyList()) }
    var shares by remember(folderId) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var reload by remember(folderId) { mutableStateOf(0) }
    var folder by remember(folderId) { mutableStateOf<FolderInfo?>(null) }
    var confirmFullSync by remember(folderId) { mutableStateOf(false) }
    var confirmRemove by remember(folderId) { mutableStateOf(false) }
    var deleteFiles by remember(folderId) { mutableStateOf(false) }
    var error by remember(folderId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(folderId, reload) {
        while (true) {
            devices = SyncEngine.devices()
            shares = SyncEngine.folderShares(folderId).toMap()
            folder = SyncEngine.folders().firstOrNull { it.id == folderId }
            delay(PEER_REFRESH_MILLIS)
        }
    }

    TabColumn(contentPadding) {
        SectionLabel(stringResource(R.string.label_folder_name))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val currentName = folder?.label.orEmpty()
                OutlinedTextField(
                    value = typedName ?: currentName,
                    onValueChange = { typedName = it },
                    enabled = folder != null,
                    label = { Text(stringResource(R.string.hint_folder_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.folder_name_help, folderId),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    enabled = folder != null && typedName != null && typedName?.trim() != currentName,
                    onClick = {
                        val name = typedName.orEmpty().trim()
                        scope.launch {
                            runCatching { SyncEngine.setFolderLabel(folderId, name) }
                                .onSuccess {
                                    error = null
                                    folder = folder?.copy(label = name.ifEmpty { folderId })
                                    typedName = null
                                    onRenamed(name.ifEmpty { folderId })
                                }
                                .onFailure { error = it.message ?: it.javaClass.simpleName }
                        }
                    },
                ) { Text(stringResource(R.string.action_save_name)) }
            }
        }

        SectionLabel(stringResource(R.string.label_folder_sync))
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(
                            if (folder?.isPhotoFolder == true) {
                                R.string.folder_photos_title
                            } else {
                                R.string.folder_on_demand_title
                            },
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        stringResource(
                            if (folder?.isPhotoFolder == true) {
                                R.string.folder_photos_summary
                            } else {
                                R.string.folder_on_demand_summary
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // A photo folder is neither selective nor writable: there is
                // nothing here to switch, and switching it would rewrite an
                // .stignore the virtual filesystem cannot hold.
                if (folder?.isPhotoFolder != true) Switch(
                    checked = folder?.isSelective == true,
                    enabled = folder != null,
                    onCheckedChange = { wantSelective ->
                        if (wantSelective) {
                            // Turning it on only stops fetching more; what is
                            // already here is ignored, not deleted.
                            scope.launch {
                                runCatching { SyncEngine.setFolderSelective(folderId, true) }
                                    .onFailure { error = it.message ?: it.javaClass.simpleName }
                                reload++
                            }
                        } else {
                            // Turning it off starts downloading the whole
                            // folder, so it gets asked about first.
                            confirmFullSync = true
                        }
                    },
                )
            }
        }

        folder?.photoError?.let {
            Text(
                photoErrorText(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // A directory of the user's own is worth naming: it is where the
        // files are, and what "remove" will leave alone.
        folder?.takeIf { !it.isInAppStorage }?.let {
            Text(
                stringResource(R.string.folder_location_summary, it.path),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel(stringResource(R.string.label_shared_with))
        Card(modifier = Modifier.fillMaxWidth()) {
            if (devices.isEmpty()) {
                EmptyNote(stringResource(R.string.shares_no_devices))
            } else {
                devices.forEachIndexed { index, device ->
                    if (index > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = shares[device.deviceId] == true,
                            onCheckedChange = { want ->
                                scope.launch {
                                    runCatching {
                                        SyncEngine.shareFolder(folderId, device.deviceId, want)
                                    }.onFailure { error = it.message ?: it.javaClass.simpleName }
                                    reload++
                                }
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            // The device's name, not seven characters of its id:
                            // the device list already knows what it is called.
                            Text(
                                device.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                if (device.isConnected) {
                                    stringResource(R.string.device_connected)
                                } else {
                                    stringResource(R.string.device_not_connected)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        error?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        OutlinedButton(onClick = { deleteFiles = false; confirmRemove = true }) {
            Text(stringResource(R.string.action_remove_folder))
        }
    }

    if (confirmFullSync) {
        AlertDialog(
            onDismissRequest = { confirmFullSync = false },
            title = { Text(stringResource(R.string.full_sync_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.full_sync_body,
                        formatBytes(folder?.globalBytes ?: 0L),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmFullSync = false
                    scope.launch {
                        runCatching { SyncEngine.setFolderSelective(folderId, false) }
                            .onFailure { error = it.message ?: it.javaClass.simpleName }
                        reload++
                    }
                }) { Text(stringResource(R.string.action_download_everything)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmFullSync = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.remove_folder_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.remove_folder_body))
                    folder?.takeIf { !it.isInAppStorage && !it.isPhotoFolder }?.let {
                        Text(stringResource(R.string.remove_folder_own_location, it.path))
                    }
                    // Opt in, not out. Unlinking leaves the downloaded files
                    // alone; deleting them is not recoverable from in here, so
                    // it has to be asked for rather than assumed.
                    //
                    // A photo folder holds no files of its own -- they are the
                    // library's -- so there is nothing to offer to delete, and
                    // offering it would read as "delete my photos".
                    //
                    // Nor is a directory the user chose: it was theirs before
                    // Dinghy synced it, and deleting it from here would take
                    // whatever else lived in it too.
                    if (folder?.isPhotoFolder != true && folder?.isInAppStorage == true) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = deleteFiles,
                                onCheckedChange = { deleteFiles = it },
                            )
                            Text(
                                stringResource(R.string.remove_folder_delete),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    if (deleteFiles) {
                        Text(
                            stringResource(R.string.remove_folder_delete_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    val delete = deleteFiles && folder?.isInAppStorage == true
                    scope.launch {
                        runCatching { SyncEngine.removeFolder(folderId, delete) }
                            .onSuccess { onRemoved() }
                            .onFailure { error = it.message ?: it.javaClass.simpleName }
                    }
                }) { Text(stringResource(R.string.action_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format("%.1f %s", value, units[unit])
}

/** The permission that reading the photo library needs, by platform version. */
private fun readImagesPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

/**
 * Asked for together: without ACCESS_MEDIA_LOCATION the system strips the GPS
 * tags out of every photo it hands over, so the backup would lose them.
 */
private fun photoPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        arrayOf(readImagesPermission(), Manifest.permission.ACCESS_MEDIA_LOCATION)
    } else {
        arrayOf(readImagesPermission())
    }

/** The app's own page in the system settings, where access can be widened. */
private fun appSettings(packageName: String): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
