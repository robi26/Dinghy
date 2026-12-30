package ch.steigis.dinghy.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.steigis.dinghy.R
import ch.steigis.dinghy.binding.core.Core
import ch.steigis.dinghy.engine.EngineState
import ch.steigis.dinghy.engine.SyncEngine
import ch.steigis.dinghy.service.SyncService
import ch.steigis.dinghy.settings.Settings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    /**
     * A folder offer to open, from a tapped notification. Held here rather
     * than read from the intent in the composition so that a tap while the app
     * is already open ([onNewIntent]) reaches it too.
     */
    private var offeredFolder by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OFFERED_FOLDER)?.let { offeredFolder = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Not on a re-creation: the tap was handled the first time round.
        if (savedInstanceState == null) offeredFolder = intent.getStringExtra(EXTRA_OFFERED_FOLDER)

        // Opening the app resumes syncing unless it was explicitly stopped.
        // Without this the node would only ever run after a manual tap, which
        // is not what a background sync daemon should do.
        if (Settings(this).syncEnabled && !SyncEngine.isRunning) {
            SyncService.start(this)
        }

        // targetSdk 36 means Android 15 and up draws this edge to edge whether
        // or not it asks to, so the insets have to be handled rather than
        // ignored. Without it the title sits under the status bar clock and the
        // bottom row sits under the gesture handle.
        enableEdgeToEdge()

        setContent {
            DinghyTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DinghyApp(
                        offeredFolder = offeredFolder,
                        onOfferOpened = { offeredFolder = null },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        SyncEngine.retryFailedPhotoFolders()
    }

    companion object {
        /** A folder ID offered by a peer, to open the add-folder screen for. */
        const val EXTRA_OFFERED_FOLDER = "ch.steigis.dinghy.OFFERED_FOLDER"
    }
}

/**
 * The top-level destinations. Splitting them up is what the bottom bar is for: everything used to be one scroll, so the device ID, the folder list, the
 * add-folder form, the add-device form and the sync settings all competed for
 * the same column.
 */
private enum class Tab(val labelRes: Int, val iconRes: Int) {
    Devices(R.string.tab_devices, R.drawable.ic_devices),
    Folders(R.string.tab_folders, R.drawable.ic_folder),
    Search(R.string.tab_search, R.drawable.ic_search),
    Settings(R.string.tab_settings, R.drawable.ic_settings),
}

/**
 * Screens pushed on top of a tab rather than reached from the bar. Small enough
 * that a navigation library would be overhead.
 */
private sealed interface Detail {
    data class Browse(val folderId: String, val label: String, val prefix: String) : Detail
    data class Search(val folderId: String, val label: String) : Detail
    data class Device(val deviceId: String, val label: String) : Detail
    data object ThisDevice : Detail
    data object AddDevice : Detail
    /** [folderId] is filled in when adding a folder a peer offered. */
    data class AddFolder(val folderId: String = "") : Detail
    data class FolderSettings(val folderId: String, val label: String) : Detail
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DinghyApp(offeredFolder: String?, onOfferOpened: () -> Unit) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(Tab.Devices) }
    var stack by remember { mutableStateOf<List<Detail>>(emptyList()) }
    val detail = stack.lastOrNull()
    // Hoisted out of BrowserScreen because the control for it is in the app
    // bar, which this owns, and because every directory level is its own
    // BrowserScreen -- the choice has to outlive any one of them.
    var browserGrid by remember { mutableStateOf(Settings(context).browserGrid) }
    // Holds each tab's saveable state while it is off screen, so switching tabs
    // -- or pushing the browser on top of one -- does not reset what the user
    // had typed or how far they had scrolled.
    val tabState = rememberSaveableStateHolder()

    BackHandler(enabled = stack.isNotEmpty()) { stack = stack.dropLast(1) }

    // A tapped offer notification: on top of the folder list, so that Back
    // lands where the new folder will be. A folder that exists here already
    // only needs sharing back, as the offer's row on the Folders tab does;
    // adding it again would fail. Telling the two apart needs the engine,
    // which a tap on a cold start can arrive before.
    LaunchedEffect(offeredFolder) {
        val id = offeredFolder ?: return@LaunchedEffect
        onOfferOpened()
        tab = Tab.Folders
        val running = withTimeoutOrNull(ENGINE_WAIT_MILLIS) {
            SyncEngine.state.first { it is EngineState.Running }
        } != null
        if (running && SyncEngine.folders().any { it.id == id }) {
            SyncEngine.shareWithOfferingDevices(id)
            stack = emptyList()
        } else {
            stack = listOf(Detail.AddFolder(id))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            when (detail) {
                                is Detail.Browse -> detail.label
                                is Detail.Search -> detail.label
                                is Detail.Device -> detail.label
                                Detail.ThisDevice -> stringResource(R.string.label_this_device)
                                Detail.AddDevice -> stringResource(R.string.label_add_device)
                                is Detail.AddFolder -> stringResource(R.string.action_add_folder_button)
                                is Detail.FolderSettings -> detail.label
                                null -> stringResource(tab.labelRes)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val crumb = when (detail) {
                            is Detail.Browse -> "/" + detail.prefix.trimEnd('/')
                            is Detail.Search -> stringResource(R.string.action_search)
                            else -> null
                        }
                        if (crumb != null) {
                            Text(
                                crumb,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (detail != null) {
                        IconButton(onClick = { stack = stack.dropLast(1) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    }
                },
                actions = {
                    if (detail is Detail.Browse) {
                        // An icon rather than a text button: with three
                        // actions in this bar, the word "Search" costs enough
                        // width to ellipsise the folder name beside it.
                        IconButton(onClick = {
                            stack = stack + Detail.Search(detail.folderId, detail.label)
                        }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_search),
                                contentDescription = stringResource(R.string.action_search),
                            )
                        }
                        IconButton(onClick = {
                            browserGrid = !browserGrid
                            Settings(context).browserGrid = browserGrid
                        }) {
                            // Shows the layout you would switch *to*, which is
                            // what makes a single button read as a toggle.
                            Icon(
                                painter = painterResource(
                                    if (browserGrid) R.drawable.ic_list else R.drawable.ic_grid,
                                ),
                                contentDescription = stringResource(
                                    if (browserGrid) {
                                        R.string.action_view_list
                                    } else {
                                        R.string.action_view_grid
                                    },
                                ),
                            )
                        }
                        IconButton(onClick = {
                            stack = stack + Detail.FolderSettings(detail.folderId, detail.label)
                        }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_settings),
                                contentDescription =
                                    stringResource(R.string.label_folder_settings),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { entry ->
                    NavigationBarItem(
                        // A tab stays selected while you are inside one of its
                        // detail screens, so browsing a folder does not leave
                        // the bar looking as though nothing is open.
                        selected = tab == entry,
                        onClick = {
                            // Re-selecting the current tab pops back to its root,
                            // which is the usual way out of a deep folder.
                            stack = emptyList()
                            tab = entry
                        },
                        icon = {
                            Icon(
                                painter = painterResource(entry.iconRes),
                                contentDescription = null,
                            )
                        },
                        label = { Text(stringResource(entry.labelRes)) },
                    )
                }
            }
        },
    ) { innerPadding ->
        val openFolder: (ch.steigis.dinghy.engine.FolderInfo) -> Unit = { folder ->
            stack = stack + Detail.Browse(folder.id, folder.label, "")
        }
        when (detail) {
            is Detail.Search -> Box(modifier = Modifier.padding(innerPadding)) {
                SearchScreen(
                    folderId = detail.folderId,
                    onOpenDirectory = { id, label, prefix ->
                        stack = stack + Detail.Browse(id, label, prefix)
                    },
                )
            }

            Detail.ThisDevice -> ThisDeviceScreen(innerPadding)

            is Detail.AddFolder -> AddFolderScreen(
                contentPadding = innerPadding,
                initialFolderId = detail.folderId,
                onAdded = { stack = stack.dropLast(1) },
            )

            is Detail.FolderSettings -> FolderSettingsScreen(
                folderId = detail.folderId,
                contentPadding = innerPadding,
                // The screens underneath carry the name in their title.
                onRenamed = { name ->
                    stack = stack.map {
                        when {
                            it is Detail.Browse && it.folderId == detail.folderId -> it.copy(label = name)
                            it is Detail.Search && it.folderId == detail.folderId -> it.copy(label = name)
                            it is Detail.FolderSettings && it.folderId == detail.folderId ->
                                it.copy(label = name)
                            else -> it
                        }
                    }
                },
                // All the way out, not one step: the browser underneath this
                // screen is showing a folder that no longer exists.
                onRemoved = { stack = emptyList() },
            )

            Detail.AddDevice -> TabColumn(innerPadding) {
                AddDeviceCard(
                    enabled = true,
                    onAdded = { stack = stack.dropLast(1) },
                )
            }

            is Detail.Device -> DeviceDetailScreen(
                deviceId = detail.deviceId,
                contentPadding = innerPadding,
                onRemoved = { stack = stack.dropLast(1) },
            )

            is Detail.Browse -> Box(modifier = Modifier.padding(innerPadding)) {
                BrowserScreen(
                    folderId = detail.folderId,
                    prefix = detail.prefix,
                    grid = browserGrid,
                    onOpenDirectory = { childPrefix ->
                        stack = stack + Detail.Browse(detail.folderId, detail.label, childPrefix)
                    },
                )
            }

            null -> tabState.SaveableStateProvider(tab.name) {
                when (tab) {
                    Tab.Devices -> DevicesScreen(
                        contentPadding = innerPadding,
                        onOpenDevice = { id, label ->
                            stack = stack + Detail.Device(id, label)
                        },
                        onOpenThisDevice = { stack = stack + Detail.ThisDevice },
                        onAddDevice = { stack = stack + Detail.AddDevice },
                    )
                    Tab.Folders -> FoldersScreen(
                        contentPadding = innerPadding,
                        onOpenFolder = openFolder,
                        onAddFolder = { stack = stack + Detail.AddFolder() },
                        onAcceptOffer = { stack = stack + Detail.AddFolder(it) },
                    )
                // No folderId: the tab searches every folder. The app bar's
                // Search action inside a folder narrows it to that one.
                    Tab.Search -> Box(modifier = Modifier.padding(innerPadding)) {
                        SearchScreen(
                            onOpenDirectory = { id, label, prefix ->
                                stack = stack + Detail.Browse(id, label, prefix)
                            },
                        )
                    }
                    Tab.Settings -> SettingsScreen(innerPadding)
                }
            }
        }
    }
}

/** Shared column treatment for a tab: insets first, then scroll, then padding. */
@Composable
internal fun TabColumn(
    contentPadding: PaddingValues,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun SettingsScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val state by SyncEngine.state.collectAsStateWithLifecycle()

    TabColumn(contentPadding) {
        // Engine control lives here rather than on Devices, which is a list of
        // peers and should stay one.
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(statusLine(state), style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            Settings(context).syncEnabled = true
                            SyncService.start(context)
                        },
                        enabled = state is EngineState.Stopped || state is EngineState.Failed,
                    ) { Text(stringResource(R.string.action_start)) }
                    OutlinedButton(
                        onClick = {
                            Settings(context).syncEnabled = false
                            SyncService.stop(context)
                        },
                        enabled = state !is EngineState.Stopped,
                    ) { Text(stringResource(R.string.action_stop)) }
                }
            }
        }

        ConditionsCard()
        Text(
            "${stringResource(R.string.label_engine)}: ${Core.coreVersion()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun statusLine(state: EngineState): String = when (state) {
    is EngineState.Stopped -> stringResource(R.string.status_stopped)
    is EngineState.Loading -> stringResource(R.string.status_loading)
    is EngineState.Starting -> stringResource(R.string.status_starting)
    is EngineState.Failed -> stringResource(R.string.status_failed, state.message)
    is EngineState.Running ->
        pluralStringResource(
            R.plurals.status_connected,
            state.connectedPeers,
            state.connectedPeers,
            state.totalPeers,
        )
}

/**
 * The conditions that silently stop background syncing, or keep it off the
 * local network. Each is checked
 * rather than assumed, because on GrapheneOS network access in particular is a
 * revocable per-app permission.
 */
@Composable
internal fun SetupWarnings() {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }

    val notificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refresh++ }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        WarningCard(
            title = stringResource(R.string.warn_notifications_title),
            body = stringResource(R.string.warn_notifications_body),
            action = stringResource(R.string.warn_notifications_action),
            onClick = { notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
        )
    }

    LocalNetworkWarning()

    val power = context.getSystemService(PowerManager::class.java)
    if (!power.isIgnoringBatteryOptimizations(context.packageName)) {
        WarningCard(
            title = stringResource(R.string.warn_battery_title),
            body = stringResource(R.string.warn_battery_body),
            action = stringResource(R.string.warn_battery_action),
            onClick = {
                // Deliberately the settings screen rather than the direct
                // REQUEST_IGNORE_BATTERY_OPTIMIZATIONS dialog: the latter is
                // policy-restricted and the user should see what they grant.
                context.startActivity(
                    Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                )
            },
        )
    }

    if (context.checkSelfPermission(Manifest.permission.INTERNET) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        WarningCard(
            title = stringResource(R.string.warn_network_title),
            body = stringResource(R.string.warn_network_body),
            action = stringResource(R.string.warn_network_action),
            onClick = {
                context.startActivity(
                    Intent(
                        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            },
        )
    }
}

/**
 * Android 17's local network permission. Without it the node cannot reach a
 * peer at a private address, so devices on the same Wi-Fi either go through a
 * relay or, with relays off, are never reached at all. Asked for here, at
 * runtime, because declaring it in the manifest is not enough.
 */
@Composable
private fun LocalNetworkWarning() {
    if (Build.VERSION.SDK_INT < ANDROID_17) return
    val context = LocalContext.current
    // Re-read on every resume: the permission can be granted or revoked in
    // the system settings while the app is in the background.
    var checks by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) checks++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val granted = remember(checks) {
        context.checkSelfPermission(ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
    }
    // Once the dialog has been declined for good, asking again does nothing
    // visible, so the button goes to the app's settings page instead.
    var useSettings by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { ok ->
        checks++
        val activity = context as? Activity
        useSettings = !ok && activity?.shouldShowRequestPermissionRationale(ACCESS_LOCAL_NETWORK) == false
    }
    if (granted) return

    WarningCard(
        title = stringResource(R.string.warn_local_network_title),
        body = stringResource(R.string.warn_local_network_body),
        action = stringResource(R.string.warn_local_network_action),
        onClick = {
            if (useSettings) {
                context.startActivity(
                    Intent(
                        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            } else {
                launcher.launch(ACCESS_LOCAL_NETWORK)
            }
        },
    )
}

/** How long a tapped offer waits for the engine before opening the add screen anyway. */
private const val ENGINE_WAIT_MILLIS = 15_000L

/** Not in the SDK this compiles against (36), so spelled out. */
private const val ANDROID_17 = 37
private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

@Composable
private fun WarningCard(title: String, body: String, action: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onClick) { Text(action) }
        }
    }
}

internal fun Context.copyToClipboard(text: String) {
    getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("device id", text))
}
