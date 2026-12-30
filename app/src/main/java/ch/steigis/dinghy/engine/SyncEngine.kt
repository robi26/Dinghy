package ch.steigis.dinghy.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import ch.steigis.dinghy.binding.core.Core
import ch.steigis.dinghy.binding.sushitrain.Change
import ch.steigis.dinghy.binding.sushitrain.Client
import ch.steigis.dinghy.binding.sushitrain.ClientDelegate
import ch.steigis.dinghy.binding.sushitrain.DownloadDelegate
import ch.steigis.dinghy.binding.sushitrain.Entry
import ch.steigis.dinghy.binding.sushitrain.SearchResultDelegate
import ch.steigis.dinghy.binding.sushitrain.ListOfStrings
import ch.steigis.dinghy.binding.sushitrain.Peer
import ch.steigis.dinghy.binding.sushitrain.Sushitrain
import ch.steigis.dinghy.photos.PHOTO_FS_TYPE
import ch.steigis.dinghy.photos.PHOTO_TREE_FS_TYPE
import ch.steigis.dinghy.photos.PhotoFolderConfig
import ch.steigis.dinghy.photos.PhotoFilesystem
import ch.steigis.dinghy.service.SyncAllowed
import ch.steigis.dinghy.service.currentSyncAllowed
import ch.steigis.dinghy.service.runConditions
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the embedded Syncthing node.
 *
 * A process singleton by necessity, not just convenience: SushitrainCore takes
 * an exclusive file lock on its database, so a second client in the same
 * process would fail to load.
 *
 * Every call into Go runs on [engineDispatcher], a single thread. That
 * serializes access (the Go side guards its own state with a mutex, but
 * ordering matters for the load/start sequence) and keeps the slow ones --
 * `load()` migrates the database -- off the main thread.
 */
object SyncEngine {
    private const val TAG = "SyncEngine"

    /**
     * Selecting a path rewrites .stignore, which makes the folder scan, and a
     * folder that is mid-scan refuses the next selection. Copying a batch of
     * files in is exactly that situation, so a busy folder is waited out.
     */
    private const val SELECT_ATTEMPTS = 10
    private const val SELECT_RETRY_MILLIS = 300L

    /** How long to let photo-library changes settle before scanning. */
    private const val PHOTO_RESCAN_DEBOUNCE_MILLIS = 30_000L

    /** Short enough to look immediate, long enough to absorb a burst of events. */
    private const val REFRESH_DELAY_MILLIS = 250L

    /** Long enough for a folder to come back after a configuration change. */
    private const val FOLDER_RESTART_MILLIS = 2_000L

    /** Single thread so calls into Go are serialized and ordered. */
    private val engineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "dinghy-engine") }
            .asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + engineDispatcher)

    private val _state = MutableStateFlow<EngineState>(EngineState.Stopped)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    /**
     * Devices seen announcing themselves on the local network, by id.
     *
     * Everything ever discovered, including peers already configured; the UI
     * filters rather than this, because a peer that is removed should reappear
     * here without waiting for the next announcement.
     */
    private val _discovered = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Change events from the engine; replay lets a late subscriber see recent activity. */
    private val _changes = MutableSharedFlow<FileChange>(replay = 16, extraBufferCapacity = 64)
    val changes: SharedFlow<FileChange> = _changes.asSharedFlow()

    private val _offers = MutableStateFlow<List<FolderOffer>>(emptyList())

    /**
     * Folders peers offer that are not synced here yet, kept current from the
     * engine's events: a peer's offer arrives with its cluster configuration,
     * and accepting one is a configuration change.
     */
    val offers: StateFlow<List<FolderOffer>> = _offers.asStateFlow()

    private var client: Client? = null

    private val _syncAllowed = MutableStateFlow<SyncAllowed>(SyncAllowed.Yes)

    /**
     * Whether the user's run conditions let peers sync right now. Enforced
     * here rather than by the service, because the DocumentsProvider can have
     * the engine running without the service.
     */
    val syncAllowed: StateFlow<SyncAllowed> = _syncAllowed.asStateFlow()

    /** Follows the run conditions for as long as the engine runs. */
    private var conditionsJob: Job? = null

    /** The last addresses the engine reported. Only touched on the engine thread. */
    private var listenAddresses: List<String> = emptyList()

    /**
     * Where a folder lands when it is added without a path of its own. A
     * folder outside it is the user's own directory, which changes what
     * removing it may do.
     */
    @Volatile
    private var appFilesPath: String? = null

    val isRunning: Boolean
        get() = _state.value is EngineState.Running

    /**
     * Starts the node if it is not already running. Safe to call repeatedly --
     * the service calls it on every start command.
     */
    suspend fun start(context: Context) = withContext(engineDispatcher) {
        if (client != null) {
            Log.i(TAG, "already started")
            return@withContext
        }

        // The client being created, for the cleanup if starting it fails.
        var created: Client? = null
        try {
            val configDir = File(context.filesDir, "config").apply { mkdirs() }
            // Folder data lives in external files: user-visible through the
            // system file manager, removed on uninstall, and reachable without
            // any storage permission.
            val filesDir = (context.getExternalFilesDir(null) ?: context.filesDir)
                .apply { mkdirs() }

            _state.value = EngineState.Loading
            appFilesPath = filesDir.canonicalPath
            Log.i(TAG, "loading engine: config=$configDir files=$filesDir")

            // Before load(): the engine instantiates a photo folder's
            // filesystem as soon as it reads that folder's configuration, and
            // an unregistered filesystem type is a folder that cannot start.
            registerPhotoFilesystem(context)

            val newClient = Sushitrain.newClient(configDir.absolutePath, filesDir.absolutePath, false)
                ?: error("SushitrainCore returned no client")
            created = newClient
            newClient.delegate = Delegate()
            // false: keep delta indexes. Resetting forces a full reindex with
            // every peer and is only for recovery.
            newClient.load(false)

            // Before start(), while nothing can connect yet: peers keep the
            // pause state of the last run, which may have been on Wi-Fi.
            val appContext = context.applicationContext
            val allowed = appContext.currentSyncAllowed()
            _syncAllowed.value = allowed
            applyPeersPaused(newClient, allowed != SyncAllowed.Yes)

            listenAddresses = emptyList()
            _state.value = EngineState.Starting
            newClient.start()
            // start() constructs the streaming server but does not bind it;
            // without this, every on-demand URL points at a closed port.
            newClient.server?.listen()
            client = newClient
            Log.i(TAG, "engine started as ${newClient.shortDeviceID()}")
            refreshState()
            followRunConditions(appContext)
        } catch (t: Throwable) {
            Log.e(TAG, "engine failed to start", t)
            client = null
            created?.let(::abandon)
            _state.value = EngineState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * Cleans up after a [start] that failed, so the next attempt in this
     * process can start: a lock left taken would refuse it, and an engine left
     * running would sync twice beside the next one.
     *
     * The client has a streaming server once start() got as far as Syncthing's
     * own start. If that then failed, Syncthing has already stopped itself and
     * closed its database, and Stop() only ends the client's event listener;
     * if it succeeded and listen() failed, Syncthing is running and Stop()
     * shuts it down. Without a server Stop() must not be called: a client that
     * failed in load() has no app, and one whose server could not be created
     * (only if generating a random key failed) has an app that never started,
     * and stopping either panics in Go, taking the process down. Its lock is
     * still released; in the second case its database stays open until the
     * process ends, which the next load() opens again beside it.
     */
    private fun abandon(failed: Client) {
        if (failed.server != null) {
            runCatching { failed.stop() }
                .onFailure { Log.w(TAG, "error while stopping the engine that failed to start", it) }
        }
        releaseLock(failed)
    }

    /**
     * Whether the folder is on-demand. Since SushitrainCore v2.8 the engine
     * reports why it could not tell (an unreadable .stignore, a folder that is
     * gone) instead of answering false. False is still the answer here, as
     * before, so one bad folder does not empty the whole folder list; the
     * reason is logged.
     */
    private fun ch.steigis.dinghy.binding.sushitrain.Folder.selective(): Boolean =
        runCatching { isSelective }.getOrElse {
            Log.w(TAG, "could not tell whether $folderID is on-demand", it)
            false
        }

    /**
     * As [selective], for an entry pinned on its own. This runs once per entry
     * of a listing or search, and a folder whose ignores cannot be read fails
     * for every one of them, so the failure is logged at most once a minute.
     */
    private fun Entry.explicitlySelected(): Boolean =
        runCatching { isExplicitlySelected }.getOrElse {
            val now = SystemClock.elapsedRealtime()
            if (now - selectionWarnedAt >= SELECTION_WARNING_INTERVAL_MILLIS) {
                selectionWarnedAt = now
                Log.w(TAG, "could not read which files are pinned; not logged again for a minute", it)
            }
            false
        }

    // Not exact under concurrent listings, which costs at most an extra line.
    @Volatile
    private var selectionWarnedAt = Long.MIN_VALUE / 2

    private fun releaseLock(stopped: Client) {
        runCatching { Core.releaseLock(stopped) }
            .onFailure { Log.w(TAG, "could not release the engine's instance lock", it) }
    }

    suspend fun stop() = withContext(engineDispatcher) {
        val running = client ?: return@withContext
        client = null
        conditionsJob?.cancel()
        conditionsJob = null
        try {
            running.stop()
            Log.i(TAG, "engine stopped")
        } catch (t: Throwable) {
            // Stop is best-effort; the process may be going away regardless.
            Log.w(TAG, "error while stopping engine", t)
        }
        // Stop() keeps the instance lock, and the process outlives the engine:
        // without this, Start after Stop failed with "it appears it is already
        // running" until the process was killed.
        releaseLock(running)
        // In this order for the same reason as in refreshState().
        _state.value = EngineState.Stopped
        _offers.value = emptyList()
    }

    /**
     * Stops the engine from a caller whose own scope is about to end, such as
     * a service being destroyed. Runs in order with any later [start].
     */
    fun stopLater() {
        scope.launch { stop() }
    }

    /**
     * Adds a peer device, optionally pinning static addresses.
     *
     * Addresses are worth setting explicitly whenever discovery cannot work --
     * across a NAT, or where local announce is blocked -- since the default is
     * "dynamic", which relies on discovery or relays. They replace that
     * default, so include "dynamic" for a device that also moves around.
     */
    suspend fun addPeer(deviceId: String, addresses: List<String> = emptyList()) =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            running.addPeer(deviceId)
            // New peers start unpaused, and the conditions only act on a change.
            if (_syncAllowed.value != SyncAllowed.Yes) {
                running.peerWithID(deviceId)?.setPaused(true)
            }
            if (addresses.isNotEmpty()) {
                running.peerWithID(deviceId)?.setAddresses(addresses.toListOfStrings())
            }
            refreshState()
        }

    /** Device IDs of configured peers, excluding this device. */
    suspend fun peerIds(): List<String> = withContext(engineDispatcher) {
        val running = client ?: return@withContext emptyList()
        val ownId = running.deviceID()
        running.peers().toList().filter { it != ownId }
    }

    /**
     * Configured peers with everything the device list needs, this device
     * excluded. Connected peers sort first, then by name, so the ones you can
     * actually reach are at the top.
     */
    suspend fun devices(): List<DeviceInfo> = withContext(engineDispatcher) {
        val running = client ?: return@withContext emptyList()
        val ownId = running.deviceID()
        running.peers().toList()
            .filter { it != ownId }
            .mapNotNull { id -> running.peerWithID(id)?.let { describe(it, id) } }
            .sortedWith(compareByDescending<DeviceInfo> { it.isConnected }
                .thenBy { it.displayName.lowercase() })
    }

    /**
     * Discovered devices that are not already configured, and are not this
     * device. Read on demand rather than kept as a flow, because "already
     * configured" changes when a peer is added or removed and the announcement
     * that put it here will not repeat just to say so.
     */
    suspend fun discoveredDevices(): List<DiscoveredDevice> = withContext(engineDispatcher) {
        val running = client ?: return@withContext emptyList()
        val known = running.peers().toList().toSet() + running.deviceID()
        _discovered.value
            .filterKeys { it !in known }
            .map { (id, addresses) -> DiscoveredDevice(id, addresses) }
            .sortedBy { it.deviceId }
    }

    suspend fun device(deviceId: String): DeviceInfo? = withContext(engineDispatcher) {
        val running = client ?: return@withContext null
        running.peerWithID(deviceId)?.let { describe(it, deviceId) }
    }

    private fun describe(peer: Peer, deviceId: String) = DeviceInfo(
        deviceId = deviceId,
        name = runCatching { peer.name() }.getOrNull().orEmpty(),
        isConnected = runCatching { peer.isConnected }.getOrDefault(false),
        isPaused = runCatching { peer.isPaused }.getOrDefault(false),
        addresses = runCatching { peer.addresses().toList() }.getOrDefault(emptyList()),
        // lastSeen is a zero Date for a peer that has never connected, which
        // reads as 1970 rather than "never" unless it is filtered out here.
        lastSeen = runCatching { peer.lastSeen()?.unixMilliseconds() }
            .getOrNull()
            ?.takeIf { it > 0 },
    )

    /** Forgets a peer. The folders it shared stay, minus this device. */
    suspend fun removeDevice(deviceId: String) = withContext(engineDispatcher) {
        val running = client ?: error("engine is not running")
        running.peerWithID(deviceId)?.remove()
        refreshState()
    }

    // ---- folders -------------------------------------------------------

    suspend fun folders(): List<FolderInfo> = withContext(engineDispatcher) {
        val running = client ?: return@withContext emptyList()
        running.folders().toList().mapNotNull { id ->
            val folder = running.folderWithID(id) ?: return@mapNotNull null
            val stats = runCatching { folder.statistics() }.getOrNull()
            val isPhotoFolder = runCatching { folder.filesystemType() }
                .getOrNull() == PHOTO_FS_TYPE
            FolderInfo(
                id = id,
                label = folder.label().ifEmpty { id },
                path = folder.path(),
                isSelective = folder.selective(),
                isPhotoFolder = isPhotoFolder,
                photoError = if (isPhotoFolder) folder.errorMessage() else null,
                // A photo folder's "path" is its layout settings, not a place.
                isInAppStorage = isPhotoFolder ||
                    appFilesPath?.let { isSameOrInside(folder.path(), it) } ?: true,
                isPaused = folder.isPaused,
                connectedPeers = folder.connectedPeerCount().toInt(),
                globalFiles = stats?.global?.files ?: 0,
                globalBytes = stats?.global?.bytes ?: 0,
                localBytes = stats?.local?.bytes ?: 0,
            )
        }
    }

    /** The error that stopped the folder's last scan, or null. */
    private fun ch.steigis.dinghy.binding.sushitrain.Folder.errorMessage(): String? =
        runCatching { state() }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }

    /** Why the photo library cannot be read, if [folderId] is a photo folder. */
    suspend fun photoFolderError(folderId: String): String? = withContext(engineDispatcher) {
        val folder = client?.folderWithID(folderId) ?: return@withContext null
        if (runCatching { folder.filesystemType() }.getOrNull() != PHOTO_FS_TYPE) return@withContext null
        folder.errorMessage()
    }

    /**
     * Scans the photo folders that failed again, for when the user comes back
     * from allowing access: the next scan would otherwise be up to an hour off.
     */
    fun retryFailedPhotoFolders() {
        scope.launch {
            val running = client ?: return@launch
            running.folders().toList().forEach { id ->
                if (photoFolderError(id) != null) running.folderWithID(id)?.rescan()
            }
        }
    }

    /**
     * Adds a folder. [onDemand] creates it selective -- ignores are set to "*",
     * so the index arrives but no content does until something is pinned.
     *
     * [path] null puts it in the app's own storage, under its ID. Otherwise it
     * is a directory the caller has already checked Dinghy can write to (see
     * `FolderAccess`); it may hold files already, which a full-sync folder
     * then sends to its peers.
     *
     * [label] is the name shown for it; blank shows the ID.
     */
    suspend fun addFolder(
        folderId: String,
        onDemand: Boolean,
        path: String? = null,
        label: String = "",
    ) = withContext(engineDispatcher) {
        val running = client ?: error("engine is not running")
        // Where the engine will put it, for the overlap check: a folder in
        // the app's storage can still land inside a directory the user chose
        // to sync, if that directory contains the app's storage.
        val root = (path?.let(::File) ?: File(appFilesPath ?: error("engine is not running"), folderId))
            .canonicalPath
        // The ID can come from a peer's offer, and "../x" would land outside.
        val appRoot = appFilesPath
        if (path == null && (appRoot == null || root == appRoot || !isSameOrInside(root, appRoot))) {
            error("the folder ID $folderId cannot be used as a directory name")
        }
        // Two folders over the same files would each see the other's
        // downloads as local changes and send them back and forth.
        running.folders().toList().forEach { otherId ->
            val other = running.folderWithID(otherId) ?: return@forEach
            if (runCatching { other.filesystemType() }.getOrNull() == PHOTO_FS_TYPE) return@forEach
            val otherRoot = File(other.path()).canonicalPath
            if (isSameOrInside(root, otherRoot) || isSameOrInside(otherRoot, root)) {
                error("$root overlaps the folder $otherId at $otherRoot")
            }
        }

        if (path == null) {
            running.addFolder(folderId, "", onDemand, false)
            labelNewFolder(running, folderId, label)
            refreshState()
            return@withContext
        }

        // The engine writes a fresh .stignore into every folder it adds. A
        // directory that was synced before (by Syncthing elsewhere, say) may
        // hold one that keeps files out of the sync, and losing it would
        // start sending them. A full-sync folder gets it back. A selective
        // folder has to own its .stignore, and the engine keeps only some
        // kinds of pattern when it makes one, so an on-demand folder over an
        // existing .stignore is refused rather than quietly losing the file.
        // One that cannot be read refuses the folder: adding it would replace
        // the file and share what it was there to keep back.
        val ignoreFile = File(root, ".stignore")
        val previousIgnores = if (ignoreFile.exists()) {
            try {
                ignoreFile.readBytes()
            } catch (e: IOException) {
                throw IOException("could not read the existing $ignoreFile, so the folder was not added", e)
            }.takeIf { it.toString(Charsets.UTF_8).isNotBlank() }
        } else {
            null
        }
        if (previousIgnores != null && onDemand) throw ExistingIgnoresException(root)

        running.addFolder(folderId, root, onDemand, false)
        // Before the ignores: it restarts the folder, and with it any scan.
        labelNewFolder(running, folderId, label)
        if (previousIgnores != null && !onDemand) {
            // Written straight to disk: the engine's own setter refuses while
            // the new folder is still starting, which is now. Syncthing reads
            // .stignore again at the start of every scan, so the rescan below
            // applies it; until then the folder is shared with nobody, and
            // [shareFolder] waits for that scan before changing that.
            ignoresRestoredFor += folderId
            try {
                ignoreFile.writeBytes(previousIgnores)
            } catch (e: IOException) {
                // Without its ignores the folder would send what they exclude.
                running.folderWithID(folderId)?.unlink()
                ignoresRestoredFor -= folderId
                runCatching { ignoreFile.writeBytes(previousIgnores) }
                    .onFailure { Log.e(TAG, "the .stignore of $root is lost", it) }
                refreshState()
                throw IOException("could not restore $ignoreFile, so the folder was not added", e)
            }
            runCatching { running.folderWithID(folderId)?.rescanSubdirectory("") }
                .onFailure { Log.w(TAG, "could not rescan $folderId", it) }
        }
        refreshState()
    }

    /**
     * Folders whose old .stignore was put back after they were added, and
     * whose files may have been indexed without it for a moment.
     */
    private val ignoresRestoredFor = mutableSetOf<String>()

    /**
     * Adds a folder that *is* the device's photo library.
     *
     * Nothing is copied into it: its files are served straight from MediaStore
     * by [PhotoFilesystem]. Send-only because the virtual filesystem cannot be
     * written to, and because a backup that can be written from the far end is
     * not a backup.
     *
     * The path a normal folder would have is where the layout settings live --
     * for a virtual filesystem the engine only passes the string through.
     */
    suspend fun addPhotoFolder(folderId: String, label: String = "") = withContext(engineDispatcher) {
        val running = client ?: error("engine is not running")
        // A new backup has nothing to lose yet, so an empty library is fine
        // for it -- unless another photo folder still relies on the check.
        val hasPhotoFolder = running.folders().toList().any { id ->
            runCatching { running.folderWithID(id)?.filesystemType() }.getOrNull() == PHOTO_FS_TYPE
        }
        if (!hasPhotoFolder) photoFilesystem?.acceptEmptyLibrary()
        running.addSpecialFolder(
            folderId,
            PHOTO_FS_TYPE,
            PhotoFolderConfig.DEFAULT_JSON,
            "sendonly",
        )
        labelNewFolder(running, folderId, label)
        running.folderWithID(folderId)?.let { folder ->
            // The virtual filesystem has nothing to watch: changes arrive as
            // MediaStore notifications instead. Left on, the folder would
            // retry a watcher it can never start, once a minute, forever.
            runCatching { folder.isWatcherEnabled = false }
                .onFailure { Log.w(TAG, "could not disable the watcher for $folderId", it) }
        }

        // That configuration change restarts the folder, which cancels the
        // scan it began when it was created ("hashing: context canceled").
        // Without another one the folder stays empty until the hourly rescan,
        // which is an hour of a backup that looks like it is not working.
        rescanAfterRestart(folderId)
        refreshState()
    }

    private fun rescanAfterRestart(folderId: String) {
        scope.launch {
            delay(FOLDER_RESTART_MILLIS)
            runCatching { client?.folderWithID(folderId)?.rescan() }
                .onFailure { Log.w(TAG, "could not scan $folderId", it) }
        }
    }

    /** Not worth failing an added folder for: it can be named later. */
    private fun labelNewFolder(running: Client, folderId: String, label: String) {
        if (label.isBlank()) return
        runCatching { running.folderWithID(folderId)?.setLabel(label.trim()) }
            .onFailure { Log.w(TAG, "could not name $folderId", it) }
    }

    private val _renames = MutableStateFlow(0)

    /** Counts folders renamed, for whoever keeps names it has to replace. */
    val renames: StateFlow<Int> = _renames.asStateFlow()

    /**
     * Changes the name a folder is shown under on this device; blank goes back
     * to its ID. The ID, the files and the other devices are not affected.
     */
    suspend fun setFolderLabel(folderId: String, label: String) = withContext(engineDispatcher) {
        val running = client ?: error("engine is not running")
        val folder = running.folderWithID(folderId) ?: error("no folder $folderId")
        folder.setLabel(label.trim())
        // Any configuration change restarts the folder and cancels its scan.
        rescanAfterRestart(folderId)
        _renames.value++
        refreshState()
    }

    /** Whether a folder is the photo library rather than files on disk. */
    suspend fun isPhotoFolder(folderId: String): Boolean = withContext(engineDispatcher) {
        val running = client ?: return@withContext false
        val folder = running.folderWithID(folderId) ?: return@withContext false
        runCatching { folder.filesystemType() }.getOrNull() == PHOTO_FS_TYPE
    }

    private var photoFilesystem: PhotoFilesystem? = null

    @Volatile
    private var photoRescanJob: Job? = null

    private fun registerPhotoFilesystem(context: Context) {
        if (photoFilesystem != null) return
        val filesystem = PhotoFilesystem(context)
        filesystem.onLibraryChanged = ::onPhotoLibraryChanged
        Sushitrain.registerCustomFilesystemType(PHOTO_TREE_FS_TYPE, filesystem)
        Core.registerPhotoFilesystem(PHOTO_FS_TYPE, PHOTO_TREE_FS_TYPE, filesystem)
        photoFilesystem = filesystem
        Log.i(TAG, "registered the photo filesystem as $PHOTO_FS_TYPE")
    }

    /**
     * A new photo is only noticed when the folder is scanned, and the virtual
     * filesystem cannot be watched, so a library change asks for the scan
     * itself.
     *
     * Debounced because MediaStore reports every write: a burst of shots, or a
     * download of fifty images, would otherwise mean fifty scans of the whole
     * library.
     */
    private fun onPhotoLibraryChanged() {
        photoRescanJob?.cancel()
        photoRescanJob = scope.launch {
            delay(PHOTO_RESCAN_DEBOUNCE_MILLIS)
            val running = client ?: return@launch
            running.folders().toList().forEach { id ->
                val folder = running.folderWithID(id) ?: return@forEach
                if (runCatching { folder.filesystemType() }.getOrNull() != PHOTO_FS_TYPE) return@forEach
                Log.i(TAG, "photo library changed; rescanning $id")
                runCatching { folder.rescan() }
                    .onFailure { Log.w(TAG, "could not rescan $id", it) }
            }
        }
    }

    /**
     * The entry's modification time, or null when there is not one.
     *
     * An entry the index has no date for comes back as a zero Date, which would
     * otherwise read as 1970 rather than being omitted.
     */
    private fun Entry.modifiedMillis(): Long? =
        runCatching { modifiedAt()?.unixMilliseconds() }.getOrNull()?.takeIf { it > 0 }

    /** Peers, paired with whether this folder is shared with each. */
    suspend fun folderShares(folderId: String): List<Pair<String, Boolean>> =
        withContext(engineDispatcher) {
            val running = client ?: return@withContext emptyList()
            val folder = running.folderWithID(folderId) ?: return@withContext emptyList()
            val ownId = running.deviceID()
            running.peers().toList()
                .filter { it != ownId }
                .map { it to folder.isSharedWithDeviceID(it) }
        }

    /**
     * Turns on-demand syncing on or off for a folder.
     *
     * The two directions are not symmetrical. Turning it on appends "*" to the
     * folder's ignores, so nothing new is fetched; files already downloaded are
     * ignored rather than deleted, and stay put. Turning it off removes that
     * pattern, which means the folder will proceed to download all of it.
     */
    suspend fun setFolderSelective(folderId: String, selective: Boolean) =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            val folder = running.folderWithID(folderId) ?: error("no folder $folderId")
            folder.setSelective(selective)
            refreshState()
        }

    /**
     * Stops syncing a folder.
     *
     * [deleteLocalFiles] is the whole decision. Unlink drops the folder from the
     * configuration and leaves whatever was downloaded sitting on the device;
     * Remove unlinks and then deletes the folder's contents. The second is not
     * recoverable from inside this app, so the caller has to say which it meant
     * rather than getting one by default.
     */
    suspend fun removeFolder(folderId: String, deleteLocalFiles: Boolean) =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            val folder = running.folderWithID(folderId) ?: error("no folder $folderId")
            if (deleteLocalFiles) folder.remove() else folder.unlink()
            refreshState()
        }

    suspend fun shareFolder(folderId: String, deviceId: String, share: Boolean) {
        val restored = withContext(engineDispatcher) { folderId in ignoresRestoredFor }
        if (share && restored) awaitIgnoresApplied(folderId)
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            running.folderWithID(folderId)?.shareWithDevice(deviceId, share, "")
        }
    }

    /**
     * Holds the first share of a folder whose .stignore was restored (see
     * [addFolder]) until a scan has run with it: a scan that started before
     * would have indexed the ignored files, and sharing would announce them.
     *
     * The rescan is asynchronous and the engine reports no scan times, so
     * "has run" is a state that was seen busy and then idle for a second
     * (between two queued scans it is idle only for a moment). A scan
     * too quick to be seen busy within [SCAN_START_GRACE_MILLIS] is taken as
     * done: only a small folder scans that fast. The engine's dispatcher is
     * not held while waiting.
     */
    private suspend fun awaitIgnoresApplied(folderId: String) {
        val started = System.currentTimeMillis()
        var sawBusy = false
        var idleSince = 0L
        val idle = withTimeoutOrNull(IGNORE_RESTORE_WAIT_MILLIS) {
            while (true) {
                val state = withContext(engineDispatcher) {
                    runCatching { client?.folderWithID(folderId)?.state() }.getOrNull()
                }
                val now = System.currentTimeMillis()
                if (state == "idle") {
                    if (idleSince == 0L) idleSince = now
                } else {
                    idleSince = 0L
                    if (state != null) sawBusy = true
                }
                val settled = idleSince != 0L && now - idleSince >= 1_000
                val graceOver = now - started > SCAN_START_GRACE_MILLIS
                if (settled && (sawBusy || graceOver)) break
                delay(200)
            }
            true
        } == true
        // Still in [ignoresRestoredFor], so the next attempt waits again.
        if (!idle) {
            throw IOException("$folderId is still scanning with its .stignore; share it again later")
        }
        withContext(engineDispatcher) { ignoresRestoredFor -= folderId }
    }

    // ---- browsing ------------------------------------------------------

    /**
     * Lists one directory level from the global index. [prefix] is "" for the
     * folder root and otherwise ends in "/".
     */
    suspend fun browse(folderId: String, prefix: String): List<EntryInfo> =
        withContext(engineDispatcher) {
            val running = client ?: return@withContext emptyList()
            val folder = running.folderWithID(folderId) ?: return@withContext emptyList()

            // The second argument is Syncthing's `returnOnlyDirectories`, not
            // "include directories": passing true hides every file.
            folder.list(prefix, false, false).toList()
                .mapNotNull { name -> entryInfo(folder, prefix + name, name) }
                .sortedWith(compareByDescending<EntryInfo> { it.isDirectory }.thenBy { it.name.lowercase() })
        }

    /**
     * How many entries a directory holds, one level deep.
     *
     * Separate from [browse] because it is the cheap half of it: the names
     * alone answer the question, so this skips the getFileInformation call per
     * child that building an [EntryInfo] needs. Counts what the *global* index
     * holds, like everything else here, so it is the same number whether or not
     * the contents were downloaded.
     */
    suspend fun childCount(folderId: String, path: String): Int =
        withContext(engineDispatcher) {
            val running = client ?: return@withContext 0
            val folder = running.folderWithID(folderId) ?: return@withContext 0
            val prefix = if (path.isEmpty()) "" else path.trimEnd('/') + "/"
            folder.list(prefix, false, false)?.count()?.toInt() ?: 0
        }

    /**
     * Pins or unpins an entry. Pinning writes a "!/path" exception ahead of the
     * catch-all "*" in .stignore, which is what makes the content arrive.
     */
    suspend fun setSelected(folderId: String, path: String, selected: Boolean) =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            val folder = running.folderWithID(folderId) ?: error("no such folder")
            val entry = folder.getFileInformation(path) ?: error("no such entry")
            entry.setExplicitlySelected(selected)
        }

    /**
     * Selects a path that is on disk but not in the index yet.
     *
     * The counterpart of [setSelected] for files this device is the source of.
     * An on-demand folder's .stignore ends in a catch-all "*", and Syncthing
     * never offers an ignored file to a peer, so a file written into such a
     * folder stays on the phone unless it is selected here. [setSelected]
     * cannot do it: it works from a global index entry, which a file that
     * exists only locally does not have.
     *
     * A folder that syncs in full ignores nothing, so there is nothing to do.
     */
    suspend fun selectLocalFile(folderId: String, path: String): Unit =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            val folder = running.folderWithID(folderId) ?: error("no folder $folderId")
            if (!folder.selective()) return@withContext

            selectWhenIdle(path) { folder.setLocalFileExplicitlySelected(path, true) }
        }

    /**
     * Selects under its new name whatever is selected at or below [from], to
     * be called *before* a rename to [to]. Afterwards would leave a moment in
     * which a scan finds the old name gone and the new one ignored: a deletion
     * on every peer, with nothing sent in its place.
     *
     * The old name stays selected so that its deletion is sent. Nothing here
     * is undone if the rename then fails: a selection without a file does no
     * harm, while the engine's deselect deletes whatever is at the path.
     */
    suspend fun selectForRename(folderId: String, from: String, to: String): Unit =
        withContext(engineDispatcher) {
            val running = client ?: error("engine is not running")
            val folder = running.folderWithID(folderId) ?: error("no folder $folderId")
            // Not selective(): that answers false when it cannot tell, which
            // here would skip the selection and lose the file on the peers.
            if (!folder.isSelective) return@withContext

            val source = from.trimEnd('/')
            val renamed = folder.selectedPaths(false).toList()
                .map { it.trimEnd('/') }
                .filter { it == source || it.startsWith("$source/") }
                .map { to + it.removePrefix(source) }
            // Empty when an ancestor is selected, which covers the new name
            // too, or when the entry is not synced at all.
            if (renamed.isEmpty()) return@withContext
            selectWhenIdle(to) { folder.setLocalPathsExplicitlySelected(renamed.toListOfStrings()) }
        }

    /** Runs [select], waiting out a folder that is busy scanning. */
    private suspend fun selectWhenIdle(path: String, select: () -> Unit) {
        var failure: Exception? = null
        repeat(SELECT_ATTEMPTS) { attempt ->
            try {
                select()
                return
            } catch (e: Exception) {
                failure = e
                Log.d(TAG, "could not select $path yet (attempt ${attempt + 1})", e)
                if (attempt < SELECT_ATTEMPTS - 1) delay(SELECT_RETRY_MILLIS)
            }
        }
        throw IOException("could not select $path: ${failure?.message}", failure)
    }

    /**
     * Asks the engine to index one path now, rather than leaving it to the
     * filesystem watcher or the hourly rescan.
     *
     * Fire-and-forget by design: the scan runs asynchronously inside the engine
     * anyway, and the caller is a file-descriptor close callback that must not
     * block on it.
     */
    fun rescanLater(folderId: String, path: String) {
        scope.launch {
            runCatching { client?.folderWithID(folderId)?.rescanSubdirectory(path) }
                .onFailure { Log.w(TAG, "could not rescan $path", it) }
        }
    }

    suspend fun entry(folderId: String, path: String): EntryInfo? =
        withContext(engineDispatcher) {
            val running = client ?: return@withContext null
            val folder = running.folderWithID(folderId) ?: return@withContext null
            entryInfo(folder, path, path.trimEnd('/').substringAfterLast('/'))
        }

    private fun entryInfo(
        folder: ch.steigis.dinghy.binding.sushitrain.Folder,
        path: String,
        name: String,
    ): EntryInfo? = try {
        folder.getFileInformation(path.trimEnd('/'))?.let { e ->
            EntryInfo(
                name = name.trimEnd('/'),
                path = e.path(),
                isDirectory = e.isDirectory,
                size = e.size(),
                isLocallyPresent = e.isLocallyPresent,
                isExplicitlySelected = e.explicitlySelected(),
                isSelected = e.isSelected,
                isConflictCopy = e.isConflictCopy,
                modifiedAt = e.modifiedMillis(),
                modifiedBy = runCatching { e.modifiedByShortDeviceID() }.getOrNull().orEmpty(),
            )
        }
    } catch (t: Throwable) {
        Log.w(TAG, "could not read entry $path", t)
        null
    }

    // ---- run conditions -------------------------------------------------

    /**
     * Pauses or resumes every peer as the run conditions change.
     *
     * Deliberately pauses *peers* rather than stopping the engine: the index
     * stays loaded, so folders remain browsable and already-downloaded files
     * remain readable while syncing is held off. For an on-demand app that is
     * the difference between "waiting" and "unusable".
     */
    private fun followRunConditions(appContext: Context) {
        conditionsJob?.cancel()
        conditionsJob = scope.launch {
            appContext.runConditions().collect { allowed ->
                val running = client ?: return@collect
                _syncAllowed.value = allowed
                applyPeersPaused(running, allowed != SyncAllowed.Yes)
                refreshState()
            }
        }
    }

    private fun applyPeersPaused(target: Client, paused: Boolean) {
        val ownId = target.deviceID()
        target.peers().toList().filter { it != ownId }.forEach { id ->
            runCatching {
                target.peerWithID(id)?.takeIf { it.isPaused != paused }?.setPaused(paused)
            }.onFailure { Log.w(TAG, "could not set paused=$paused on $id", it) }
        }
    }

    // ---- search -----------------------------------------------------------

    /**
     * Searches file names in the global index, so it finds files that are not
     * downloaded. Results arrive through a delegate; this collects them.
     */
    suspend fun search(
        text: String,
        folderId: String = "",
        maxResults: Long = 200,
    ): List<EntryInfo> = withContext(engineDispatcher) {
        val running = client ?: return@withContext emptyList()
        if (text.isBlank()) return@withContext emptyList()

        val results = mutableListOf<EntryInfo>()
        val job = coroutineContext[Job]
        running.search(
            text,
            object : SearchResultDelegate {
                override fun result(entry: Entry?) {
                    val e = entry ?: return
                    runCatching {
                        // A search with no folderId spans every folder, so each
                        // result has to carry its own.
                        val folder = runCatching { e.folder }.getOrNull()
                        results.add(
                            EntryInfo(
                                name = e.fileName(),
                                path = e.path(),
                                isDirectory = e.isDirectory,
                                size = e.size(),
                                isLocallyPresent = e.isLocallyPresent,
                                isExplicitlySelected = e.explicitlySelected(),
                                isSelected = e.isSelected,
                                isConflictCopy = e.isConflictCopy,
                                modifiedAt = e.modifiedMillis(),
                                modifiedBy = runCatching { e.modifiedByShortDeviceID() }
                                    .getOrNull().orEmpty(),
                                folderId = folder?.folderID.orEmpty(),
                                folderLabel = folder?.let {
                                    runCatching { it.label() }.getOrNull()?.ifEmpty { null }
                                } ?: folder?.folderID.orEmpty(),
                            ),
                        )
                    }
                }

                override fun isCancelled(): Boolean = job?.isActive == false
            },
            maxResults,
            folderId,
            "",
        )
        results
    }

    /**
     * Starts the engine and waits until it is usable, for callers that cannot
     * suspend and have nothing to show until it is -- notably the
     * DocumentsProvider, which the system may invoke in a cold process.
     */
    fun ensureStartedBlocking(context: Context, timeoutMillis: Long = 20_000): Boolean =
        runBlocking {
            if (isRunning) return@runBlocking true
            // In the engine's scope: a load in progress cannot be cancelled,
            // so starting it from in here would outlast the timeout.
            val starting = scope.launch { start(context) }
            withTimeoutOrNull(timeoutMillis) {
                starting.join()
                isRunning
            } == true
        }

    /** Absolute on-device path of a folder's root. */
    suspend fun folderPath(folderId: String): String? = withContext(engineDispatcher) {
        client?.folderWithID(folderId)?.path()
    }

    // ---- on-demand access ----------------------------------------------

    /**
     * A signed localhost URL serving this entry, fetching blocks from peers as
     * they are read. Range requests work against files that were never
     * downloaded, which is what makes streaming and previewing possible.
     */
    suspend fun onDemandUrl(folderId: String, path: String): String? =
        withContext(engineDispatcher) {
            val running = client ?: return@withContext null
            val folder = running.folderWithID(folderId) ?: return@withContext null
            folder.getFileInformation(path)?.onDemandURL()
        }

    /**
     * Downloads one entry to [destination], reporting progress as a fraction.
     * Unlike pinning, this does not change the folder's selection -- it is a
     * one-off copy, for "save to my device" rather than "keep this in sync".
     */
    suspend fun download(
        folderId: String,
        path: String,
        destination: File,
        onProgress: (Double) -> Unit,
    ): String = withContext(engineDispatcher) {
        val running = client ?: error("engine is not running")
        val folder = running.folderWithID(folderId) ?: error("no such folder")
        val entry = folder.getFileInformation(path) ?: error("no such entry")

        // isCancelled() is called from Go on a non-coroutine thread, so the
        // caller's Job is captured here rather than looked up inside it.
        val callerJob = coroutineContext[Job]
        val result = CompletableDeferred<String>()
        entry.download(
            destination.absolutePath,
            object : DownloadDelegate {
                override fun onProgress(fraction: Double) = onProgress(fraction)
                override fun onFinished(path: String?) {
                    result.complete(path.orEmpty())
                }

                override fun onError(error: String?) {
                    result.completeExceptionally(RuntimeException(error ?: "download failed"))
                }

                override fun isCancelled(): Boolean = callerJob?.isActive == false
            },
        )
        result.await()
    }

    /** Recomputes the observable state from the engine. Cheap; safe to call often. */
    suspend fun refresh() = withContext(engineDispatcher) { refreshState() }

    private val refreshPending = AtomicBoolean(false)

    /**
     * [refreshState] for the engine's events, which come in bursts while
     * syncing: those within [REFRESH_DELAY_MILLIS] share one refresh.
     */
    private fun requestRefresh() {
        if (!refreshPending.compareAndSet(false, true)) return
        scope.launch {
            delay(REFRESH_DELAY_MILLIS)
            // Cleared first, so an event during the refresh asks for another.
            refreshPending.set(false)
            refreshState()
        }
    }

    private fun refreshState() {
        val running = client ?: return
        // Offers before the state: whoever waits for Running (the offer
        // notifications) must not see it paired with an empty list that only
        // means "not read yet", which would read as every offer withdrawn.
        runCatching { _offers.value = readOffers(running) }
            .onFailure { Log.w(TAG, "could not read folder offers", it) }
        try {
            val ownId = running.deviceID()
            // Syncthing's device list always contains the local device, so it
            // has to be excluded or a fresh install reports one peer.
            val peerCount = running.peers().toList().count { it != ownId }
            _state.value = EngineState.Running(
                deviceId = ownId,
                shortDeviceId = running.shortDeviceID(),
                connectedPeers = running.connectedPeerCount().toInt(),
                totalPeers = peerCount,
                folders = running.folders()?.count()?.toInt() ?: 0,
                listenAddresses = listenAddresses,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "could not read engine state", t)
        }
    }

    private fun readOffers(running: Client): List<FolderOffer> =
        running.pendingFolderIDs().toList().sorted().mapNotNull { folderId ->
            val offeredBy = running.devicesPendingFolder(folderId).toList()
                .map { id -> id to (running.peerWithID(id)?.let { describe(it, id).displayName } ?: id) }
            if (offeredBy.isEmpty()) return@mapNotNull null
            FolderOffer(
                folderId = folderId,
                label = runCatching { Core.pendingFolderLabel(running, folderId) }
                    .onFailure { Log.w(TAG, "could not read the name of $folderId", it) }
                    .getOrDefault(""),
                offeredBy = offeredBy,
                existsHere = running.folderWithID(folderId)?.exists() == true,
                isEncrypted = runCatching { running.isPendingFolderOfferedReceiveEncrypted(folderId) }
                    .getOrDefault(false),
            )
        }

    /**
     * Shares [folderId] back with every device offering it, which is what
     * accepting an offer means: a folder that is not shared with the device
     * that offered it never receives anything from it.
     *
     * Runs in the background, because [shareFolder] may wait for a scan.
     */
    fun shareWithOfferingDevices(folderId: String) {
        scope.launch {
            val devices = _offers.value.firstOrNull { it.folderId == folderId }?.offeredBy
                ?.map { it.first }
                ?: runCatching { client?.devicesPendingFolder(folderId).toList() }.getOrNull()
                ?: emptyList()
            devices.forEach { deviceId ->
                runCatching { shareFolder(folderId, deviceId, true) }
                    .onFailure { Log.w(TAG, "could not share $folderId with $deviceId", it) }
            }
            refreshState()
        }
    }

    /**
     * Receives callbacks from Go. These arrive on Go-owned threads, so nothing
     * here may block or touch the UI directly -- each one only pokes a flow.
     */
    private class Delegate : ClientDelegate {
        override fun onEvent(event: String?) {
            // Connection and configuration events both change what the UI shows.
            requestRefresh()
        }

        // New in SushitrainCore v2.8. The screens poll for their own data, so
        // a finished scan only needs the same refresh as any other event.
        override fun onFolderScanFinished(folderID: String?) {
            requestRefresh()
        }

        override fun onDeviceDiscovered(deviceID: String?, addresses: ListOfStrings?) {
            val id = deviceID ?: return
            Log.i(TAG, "discovered device $id")
            // Announcements repeat, so this replaces rather than accumulates:
            // the newest addresses are the ones worth dialling.
            _discovered.value = _discovered.value + (id to addresses.toList())
        }

        override fun onListenAddressesChanged(addresses: ListOfStrings?) {
            val list = addresses.toList()
            scope.launch {
                listenAddresses = list
                val current = _state.value
                if (current is EngineState.Running) {
                    _state.value = current.copy(listenAddresses = list)
                }
            }
        }

        override fun onChange(change: Change?) {
            val c = change ?: return
            _changes.tryEmit(
                FileChange(
                    folderId = c.folderID.orEmpty(),
                    path = c.path.orEmpty(),
                    action = c.action.orEmpty(),
                    shortDeviceId = c.shortID.orEmpty(),
                ),
            )
        }

        override fun onMeasurementsUpdated() = Unit
    }
}

data class FileChange(
    val folderId: String,
    val path: String,
    val action: String,
    val shortDeviceId: String,
)

internal fun List<String>.toListOfStrings(): ListOfStrings =
    ListOfStrings().also { out -> forEach(out::append) }

/**
 * An on-demand folder was asked for over a directory that has an .stignore
 * of its own, which making it on-demand would replace.
 */
class ExistingIgnoresException(val path: String) :
    IllegalStateException("$path has an .stignore that on-demand would replace")

/** Whether [path] is [root] or somewhere below it, both taken as absolute paths. */
private const val IGNORE_RESTORE_WAIT_MILLIS = 10 * 60 * 1000L
private const val SELECTION_WARNING_INTERVAL_MILLIS = 60_000L
private const val SCAN_START_GRACE_MILLIS = 5_000L

internal fun isSameOrInside(path: String, root: String): Boolean {
    val p = File(path).absolutePath.trimEnd('/')
    val r = File(root).absolutePath.trimEnd('/')
    return p == r || p.startsWith("$r/")
}

/** gomobile exposes string slices as [ListOfStrings] rather than as arrays. */
internal fun ListOfStrings?.toList(): List<String> {
    val list = this ?: return emptyList()
    return (0 until list.count()).mapNotNull { list.itemAt(it) }
}
