package com.actionanand.ar.dropboxsync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.dropbox.core.DbxRequestConfig
import com.dropbox.core.android.Auth
import com.dropbox.core.v2.DbxClientV2
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class DropboxSyncEnvironment(
    val now: () -> Long = System::currentTimeMillis,
    val connectivity: StateFlow<BackupConnectivity>? = null,
    val foreground: StateFlow<Boolean>? = null,
    val scheduleClock: () -> ZonedDateTime = { ZonedDateTime.now() },
    val client: ((Credential) -> DbxClientV2)? = null,
)

/** Initialize one instance per namespace in Application.onCreate in the default Android process. */
class DropboxSync<T : Any> private constructor(
    private val context: Context,
    val config: DropboxSyncConfig,
    private val adapter: BackupDataAdapter<T>,
    private val legacy: LegacyStorageMapping?,
    private val demonstration: BackupRemote?,
    private val workId: String,
    identityId: String,
    datasetId: String,
    private val priorScope: String,
    private val previousNames: PreviousBackupNaming?,
    val preferencePolicy: BackupPreferencePolicy,
    val passwordPolicy: PasswordPolicy,
    val weakPasswordTerms: Set<String>,
    private val environment: DropboxSyncEnvironment,
) {
    // Keep the existing constructor bridge used by the Kotlin companion factory.
    private constructor(
        context: Context, config: DropboxSyncConfig, adapter: BackupDataAdapter<T>,
        legacy: LegacyStorageMapping?, demonstration: BackupRemote?, workId: String,
        identityId: String, datasetId: String, priorScope: String, previousNames: PreviousBackupNaming?,
        preferencePolicy: BackupPreferencePolicy, passwordPolicy: PasswordPolicy, weakPasswordTerms: Set<String>,
    ) : this(context, config, adapter, legacy, demonstration, workId, identityId, datasetId, priorScope,
        previousNames, preferencePolicy, passwordPolicy, weakPasswordTerms, DropboxSyncEnvironment())

    private val appId = context.packageName
    private val datasetScope = datasetId
    private val temporaryDirectory = java.io.File(context.cacheDir, "ar-sync-work-$datasetScope")
    private val store = DeviceStore(context, datasetId)
    private val identity = DeviceStore(context, identityId)
    private val oauthStore = DeviceStore(context, sha256(appId + "/oauth"))
    private val scheduler = SyncWork(context, workId)
    private val workerCancellations by lazy { context.getSharedPreferences("ar-worker-cancel-$workId", Context.MODE_PRIVATE) }
    private val connectivityMonitor by lazy { BackupConnectivityMonitor.get(context) }
    /** Active default network capabilities. Demonstration providers do not need internet. */
    val connectivity = environment.connectivity ?: connectivityMonitor.state

    fun isNetworkEligible(policy: BackupNetwork): Boolean =
        demonstration != null || (environment.connectivity?.value ?: connectivityMonitor.current()).allows(policy)
    private val lock = Mutex()
    private val epoch = AtomicLong()
    private val connectionPublication = Any()
    private val refreshLock = Mutex()
    private val refreshSequence = AtomicLong()
    private var lastRefresh: Pair<Long, SyncResult<ConnectionState>>? = null
    private var connectionRecovery: Job? = null
    private val recoveryRequests = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = BackupOperations(context, scope, workId)
    val operationState = operations.state
    val unconsumedRestoreOperationIds = operations.unconsumedRestoreIds
    // Read and written only under the engine mutex.
    private var engineOperation: RunningBackup? = null
    private val mutable = MutableStateFlow(DropboxSyncState(config.enabled, config.initialSchedule))
    val state = mutable.asStateFlow()
    val networkEligible = combine(connectivity, state) { network, current ->
        demonstration != null || network.allows(current.schedule.network)
    }.stateIn(scope, SharingStarted.Eagerly, isNetworkEligible(config.initialSchedule.network))
    private val transfers = MutableStateFlow<BackupTransferProgress?>(null)
    val transferProgress = transfers.asStateFlow()
    private val resetting = MutableStateFlow(false)
    /** True when the connected account has an unfinished, explicitly confirmed reset. */
    val passwordResetPending = resetting.asStateFlow()
    @Volatile private var resetReview: PasswordResetReview? = null
    @Volatile private var resetReviewEpoch: Long? = null

    // UI prompt history belongs to the application-scoped instance, not an Activity/composition.
    private val offeredRestore = AtomicReference<Pair<String, BackupFile>?>(null)
    private val offeredUnlock = AtomicReference<Pair<String, BackupFile>?>(null)
    private val connectionSession = MutableStateFlow<String?>(null)
    /** Opaque identity for dialog state tied to the verified connection. */
    val connectionGeneration = connectionSession.asStateFlow()
    private val lockedHead = MutableStateFlow<BackupFile?>(null)
    /** Revision that required a password during the most recent read-only comparison. */
    val backupRequiringPassword = lockedHead.asStateFlow()
    private var prepared: BackupEngine.PreparedRestore<T>? = null
    private var preparedGeneration: String? = null
    private var preparedEpoch: Long? = null

    init {
        scope.launch { adapter.changes.collect { mutable.update { it.copy(localDirty = true) } } }
        operations.reconcileRecoveredWaits(::isCurrentWaitingWork, scheduler::awaitWaitEnd)
    }

    private fun observeAutomaticRecovery() {
        // Post to main so the host can install its authorization options in Application.onCreate.
        scope.launch(Dispatchers.Main) {
            val foreground = environment.foreground ?: ProcessLifecycleOwner.get().lifecycle.currentStateFlow
                .map { it.isAtLeast(Lifecycle.State.STARTED) }.distinctUntilChanged()
            foreground.collect { if (it) requestScheduleRecovery() }
        }
        scope.launch {
            // Also repair a cold start with no Activity, or a network that returns
            // while WorkManager's process remains alive in the background.
            combine(networkEligible, state, resetting) { eligible, current, reset ->
                Triple(eligible && current.enabled, current.password, reset)
            }.distinctUntilChanged().collect { (eligible, _, _) ->
                if (eligible) requestScheduleRecovery()
            }
        }
        scope.launch(Dispatchers.Main) {
            requestScheduleRecovery()
            withContext(Dispatchers.IO) {
                for (event in recoveryRequests) {
                    if (!operations.options.isAuthorized()) continue
                    // Retry a transient WorkManager/storage initialization failure
                    // without polling the provider or mutating existing work.
                    for (attempt in 0..2) {
                        try {
                            lock.withLock {
                                val owner = epoch.get()
                                val active = {
                                    if (owner != epoch.get() || !operations.options.isAuthorized()) fail(SyncError.SESSION_CHANGED)
                                }
                                active()
                                migratePreviousScope(active)
                                val binding = identity.binding()
                                val saved = settings()
                                // Read the binding and the published session together.
                                // A disconnected app has no automatic cloud work to start.
                                val mayImport = legacy != null && config.appKey.isNotEmpty() && !identity.wasBound()
                                if (saved.enabled && connectionSession.value == null && (binding != null || mayImport))
                                    recoverColdConnection()
                                if (binding != null) reconcileSchedule(saved, binding, active = active)
                            }
                            break
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: SyncException) {
                            if (error.error == SyncError.SESSION_CHANGED) break
                            if (attempt < 2) delay(1_000L shl attempt)
                        } catch (error: Exception) {
                            if (attempt < 2) delay(1_000L shl attempt)
                            else Log.w("ARDropboxSync", "Schedule reconciliation failed: ${error.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
    }

    private fun requestScheduleRecovery() { recoveryRequests.trySend(Unit) }

    suspend fun refreshConnection(): SyncResult<ConnectionState> = refreshConnection(recovering = false)

    private suspend fun refreshConnection(recovering: Boolean): SyncResult<ConnectionState> {
        val sequence = refreshSequence.get()
        return refreshLock.withLock {
            val owner = epoch.get()
            if (sequence != refreshSequence.get()) {
                lastRefresh?.takeIf { it.first == owner }?.let { return@withLock it.second }
            }
            refreshConnectionOnce(recovering).also {
                val error = (it as? SyncResult.Failure)?.error
                // A different binding can already be waiting to verify after a stale refresh.
                lastRefresh = if (error == SyncError.SESSION_CHANGED || error == SyncError.BUSY) null else owner to it
                refreshSequence.incrementAndGet()
            }
        }
    }

    private suspend fun refreshConnectionOnce(recovering: Boolean): SyncResult<ConnectionState> = operation { active ->
        DropboxRemote.clearTemporaryBackups(temporaryDirectory)
        var settings = settings()
        if (!settings.enabled) {
            scheduler.cancelAll()
            return@operation state.value.connection
        }
        if (state.value.connection.status == ConnectionStatus.AUTHORIZING) return@operation state.value.connection
        if (!operations.options.isAuthorized()) fail(SyncError.SESSION_CHANGED)
        var binding = identity.binding()
        var imported = false
        if (binding == null && legacy != null && config.appKey.isNotEmpty() && !identity.wasBound()) {
            identity.legacyCredential(legacy.credentials)?.let { credential ->
                checkNetwork(settings.schedule.network)
                val account = verify(credential)
                active()
                settings = migrateLegacyState(context, store, config, account, legacy, settings)
                active()
                writeSettings(settings)
                identity.saveBinding(account)
                binding = account
                imported = true
            }
        }
        val current = binding
        if (current == null) {
            scheduler.cancelAll()
        } else {
            synchronized(connectionPublication) {
                active()
                if (connectionSession.value != current.generation && state.value.connection.status != ConnectionStatus.UNVERIFIED) {
                    publishConnection(null, ConnectionStatus.UNVERIFIED)
                }
            }
            checkNetwork(settings.schedule.network)
            try {
                respectingProviderBackoff(current) { if (!imported) verifiedClient(current, it) }
            } catch (error: SyncException) {
                active()
                if (!operations.options.isAuthorized() || identity.binding()?.generation != current.generation)
                    fail(SyncError.SESSION_CHANGED)
                throw error
            }
            try {
                reconcileSchedule(settings, current, active = active)
            } catch (error: Exception) {
                if (error is CancellationException || error is SyncException && error.error == SyncError.SESSION_CHANGED)
                    throw error
                // A scheduling failure does not invalidate the verified account.
                requestScheduleRecovery()
            }
        }
        synchronized(connectionPublication) {
            active()
            if (!operations.options.isAuthorized() || identity.binding()?.generation != current?.generation)
                fail(SyncError.SESSION_CHANGED)
            if (current == null || !recovering || connectionSession.value != current.generation) publishConnection(current)
        }
        state.value.connection
    }

    private fun recoverColdConnection() = synchronized(connectionPublication) {
        if (connectionRecovery?.isActive == true) return@synchronized
        connectionRecovery = scope.launch {
            var recovering = false
            var retryDelay = 2_000L
            while (true) {
                val error = refreshConnection(recovering) as? SyncResult.Failure ?: return@launch
                when (error.error) {
                    SyncError.BUSY -> {
                        operationState.first { it?.active != true && it?.canCancel != true }
                        delay(100)
                    }
                    SyncError.NETWORK, SyncError.RATE_LIMITED -> {
                        val wasEligible = isNetworkEligible(state.value.schedule.network)
                        recovering = true
                        if (error.error == SyncError.RATE_LIMITED || wasEligible) {
                            delay(maxOf(retryDelay, error.retryAfterMillis ?: 0))
                            retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
                        }
                        combine(connectivity, state) { network, current ->
                            demonstration != null || network.allows(current.schedule.network)
                        }.first { it }
                    }
                    else -> return@launch
                }
            }
        }
    }

    private fun migratePreviousScope(active: () -> Unit) {
        if (store.read("scope-migration") != null) return
        val prior = DeviceStore(context, priorScope)
        val oldBinding = prior.binding()
        if (oldBinding != null && (demonstration != null || config.appKey.isNotEmpty())) {
            active()
            val account = oldBinding.account
            if (store.journal(account).read() == JournalState()) {
                store.journal(account).write(prior.journal(account).read())
            }
            val password = prior.password(account)
            try {
                if (password != null && !store.rotationPending(account) && !store.hasPassword(account)) {
                    store.savePassword(account, password)
                }
            } finally {
                password?.fill('\u0000')
            }
            if (store.readSettings() == null) prior.readSettings()?.let(store::writeSettings)
            if (!identity.wasBound()) identity.saveBinding(oldBinding)
        } else if (prior.wasBound() && !identity.wasBound()) {
            identity.saveBinding(null)
        }
        SyncWork(context, priorScope).cancelAll()
        store.write("scope-migration", JSONObject())
    }

    suspend fun connect(activity: Activity): SyncResult<Unit> = operation { active ->
        val preferences = requireEnabled()
        if (demonstration != null) {
            activate(Binding(null, sha256("demonstration"), "Local demonstration", generation()))
            return@operation
        }
        val scheme = config.callbackScheme ?: fail(SyncError.MISSING_APP_KEY)
        checkNetwork(preferences.schedule.network)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(scheme + "://1/connect"))
            .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(appId)
        val callback = context.packageManager.resolveActivity(intent, 0)?.activityInfo
        if (activity.packageName != appId || callback?.name != "com.dropbox.core.android.AuthActivity" ||
            !callback.exported) fail(SyncError.CALLBACK_CONFIGURATION)
        oauthLock.withLock {
            val pending = oauthStore.read("pending")
            val age = System.currentTimeMillis() - (pending?.optLong("started") ?: 0)
            if (pending?.optString("owner") != workId && age in 0L..OAuthPolicy.callbackTimeoutMillis) fail(SyncError.BUSY)
            try {
                oauthStore.write("pending", JSONObject().put("owner", workId).put("started", System.currentTimeMillis()))
                active()
                connectionRecovery?.cancel()
                mutable.update { it.copy(connection = ConnectionState(ConnectionStatus.AUTHORIZING)) }
                withContext(Dispatchers.Main.immediate) {
                    Auth.startOAuth2PKCE(activity, config.appKey, DbxRequestConfig(appId), OAuthPolicy.requiredScopes.toList())
                }
            } catch (error: Exception) {
                oauthStore.write("pending", JSONObject())
                restoreConnectionAfterAuthorization()
                if (error is CancellationException || error is SyncException) throw error
                fail(SyncError.CALLBACK_CONFIGURATION)
            }
        }
    }

    /** Call from the launching Activity when it resumes after Dropbox authorization. */
    suspend fun finishAuthorization(): SyncResult<Unit> = operation { active ->
        val result = oauthLock.withLock {
            val marker = oauthStore.read("pending")
            if (marker?.optString("owner") != workId) return@operation
            val age = System.currentTimeMillis() - marker.getLong("started")
            oauthStore.write("pending", JSONObject())
            Triple(Auth.getDbxCredential(), Auth.getScope()?.split(' ')?.toSet().orEmpty(), age)
        }
        val (returned, scopes, age) = result
        try {
            requireEnabled()
            val returnedKey = returned?.let { it.appKey ?: "" }
            OAuthPolicy.check(config.appKey, returnedKey, !returned?.refreshToken.isNullOrBlank(), scopes, age)?.let(::fail)
            val credential = requireNotNull(returned)
            val binding = verify(Credential(credential.accessToken, credential.refreshToken, credential.expiresAt))
            active()
            activate(binding)
        } catch (error: SyncException) {
            restoreConnectionAfterAuthorization()
            throw error
        }
    }

    /** Invalidates the current operation and clears the local session before remote revocation. */
    suspend fun disconnect(): SyncResult<Unit> {
        epoch.incrementAndGet()
        interruptBackgroundOperation()
        return operation(invalidate = true) {
            val binding = identity.binding()
            val current = settings()
            if (binding != null && current.retryAt > 0 && current.retryAccount == null) {
                writeSettings(current.copy(retryAccount = binding.account))
            }
            identity.saveBinding(null)
            offeredRestore.set(null)
            clearAuthorization()
            scheduler.cancelAll()
            publishConnection(null)
            val credential = binding?.credential
            if (binding != null && credential != null) {
                val backoff = ProviderBackoff(binding.account)
                if (backoff.remaining() == 0L) {
                    provider(backoff::recordRetryAfter) { client(credential).auth().tokenRevoke() }
                }
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean): SyncResult<Unit> {
        epoch.incrementAndGet()
        interruptBackgroundOperation()
        return operation(invalidate = true) {
            val current = settings()
            val next = current.copy(enabled = enabled && config.enabled)
            writeSettings(next)
            clearPreview()
            if (!next.enabled) {
                clearAuthorization()
                scheduler.cancelAll()
                mutable.update { it.copy(backups = emptyList(), change = null, backupListStale = false) }
            } else {
                identity.binding()?.let {
                    scheduler.configure(next.schedule, it.generation)
                    if (connectionSession.value == null) recoverColdConnection()
                }
            }
        }
    }

    suspend fun setSchedule(schedule: BackupSchedule): SyncResult<Unit> = operation(worker = true) {
        requireEnabled()
        writeSettings(settings().copy(schedule = schedule, selectedAt = System.currentTimeMillis(), window = 0))
        operations.retireWaiting()
        val binding = identity.binding()
        if (binding == null) scheduler.cancelAll() else scheduler.configure(schedule, binding.generation)
    }

    fun cancelPendingWork() {
        // Cancel the currently due window even if WorkManager removes its UUID
        // before a subsequent application launch can reconcile the schedule.
        val saved = store.readSettings()
        val binding = identity.binding()
        if (saved != null && binding != null) {
            latestScheduleWindow(saved.schedule, environment.scheduleClock())?.let {
                workerCancellations.edit().putLong(scheduleCancellationKey(saved, binding), it).apply()
            }
        }
        operationState.value?.takeIf { it.type == BackupOperationType.SCHEDULED_BACKUP && it.canCancel }
            ?.let { cancelOperation(it.id) }
        interruptBackgroundOperation()
        scheduler.cancelAll()
    }

    /** Invalidate the active transfer without removing the saved WorkManager schedule. */
    fun cancelActiveTransfer() {
        if (transfers.value == null) return
        val current = operationState.value
        if (current?.background == true || current?.type == BackupOperationType.SCHEDULED_BACKUP) {
            cancelOperation(current.id)
        } else epoch.incrementAndGet()
    }

    suspend fun listBackups(): SyncResult<List<BackupFile>> = withEngine { _, engine ->
        try {
            engine.list().also { files -> mutable.update { it.copy(backups = files, backupListStale = false) } }
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: Exception) {
            mutable.update { it.copy(backupListStale = true) }
            throw error
        }
    }

    suspend fun checkForChanges(): SyncResult<ChangeCheck> = withEngine { binding, engine ->
        lockedHead.value = null
        mutable.update { it.copy(change = null) }
        withPassword(binding) { password -> engine.check(password) { lockedHead.value = it }.also { value ->
            if (state.value.password == PasswordStatus.REQUIRED) publishPassword(binding)
            mutable.update { it.copy(change = value, localDirty = value.decision != SyncDecision.CURRENT) }
        } }
    }

    suspend fun syncNow(): SyncResult<BackupOutcome> = synchronize()
    suspend fun manualBackup(): SyncResult<BackupOutcome> = synchronize(force = true)
    suspend fun keepLocal(conflict: ConflictTicket): SyncResult<BackupOutcome> = synchronize(chooseLocal = conflict)

    /** Set at application initialization. An active operation retains its options. */
    fun configureOperations(options: BackupOperationOptions) {
        operations.options = options
        operations.retireUnauthorizedRecoveredWaits()
        requestScheduleRecovery()
    }
    val operationOptions: BackupOperationOptions get() = operations.options
    val backgroundRestoreAllowed: Boolean get() = operations.options.allowBackgroundRestore

    fun cancelOperation(id: String): Boolean = operations.requestCancellation(id)

    /** Invalidate background access when the host locks, logs out or replaces its dataset. */
    fun interruptBackgroundOperation(): Boolean {
        synchronized(connectionPublication) {
            epoch.incrementAndGet()
            connectionRecovery?.cancel()
            offeredRestore.set(null)
            offeredUnlock.set(null)
            if (!operations.options.isAuthorized() && state.value.connection.status != ConnectionStatus.DISCONNECTED)
                publishConnection(null, ConnectionStatus.UNVERIFIED)
            else mutable.update { it.copy(restore = null) }
        }
        return operations.invalidate()
    }

    fun setOperationMinimized(id: String, minimized: Boolean): Boolean = operations.minimize(id, minimized)
    fun remainingForegroundWaitMillis(id: String): Long? = operations.remainingWait(id)

    fun consumeOperationRestoreReport(id: String): RestoreReport? = operations.consumeRestoreNotice(id, connectionSession.value)

    fun startSync(force: Boolean = false): SyncResult<BackupOperationHandle<BackupOutcome>> =
        start(if (force) BackupOperationType.FORCED_BACKUP else BackupOperationType.SYNC) { synchronize(force) }

    fun startDiscovery(): SyncResult<BackupOperationHandle<ChangeCheck>> =
        start(BackupOperationType.DISCOVERY) { checkForChanges() }

    fun startKeepLocal(conflict: ConflictTicket): SyncResult<BackupOperationHandle<BackupOutcome>> =
        start(BackupOperationType.KEEP_LOCAL) { keepLocal(conflict) }

    fun startRestorePreview(file: BackupFile, requireCurrent: Boolean = false): SyncResult<BackupOperationHandle<RestoreTicket>> =
        start(BackupOperationType.PREVIEW) { preparePreview(file, null, requireCurrent) }

    fun startRestorePreview(
        file: BackupFile, password: CharArray, requireCurrent: Boolean = false,
    ): SyncResult<BackupOperationHandle<RestoreTicket>> {
        val temporary = password.copyOf()
        return start(BackupOperationType.PREVIEW, { temporary.fill('\u0000') }) {
            preparePreview(file, temporary, requireCurrent)
        }
    }

    /** Requires an adapter authorized to apply its transaction on an application-scoped operation. */
    fun startRestore(ticket: RestoreTicket, mode: RestoreMode): SyncResult<BackupOperationHandle<RestoreReport>> {
        if (!operations.options.allowBackgroundRestore) return SyncResult.Failure(SyncError.PERMISSION)
        return start(BackupOperationType.RESTORE) { restore(ticket, mode) }
    }

    fun startResumePasswordReset(): SyncResult<BackupOperationHandle<PasswordResetOutcome>> =
        start(BackupOperationType.PASSWORD_RESET) { resumePasswordReset() }

    /** Continue a durable reset after the user confirms a renewed review. */
    fun startPasswordReset(review: PasswordResetReview): SyncResult<BackupOperationHandle<PasswordResetOutcome>> =
        start(BackupOperationType.PASSWORD_RESET) { confirmPasswordReset(review) }

    fun startPasswordSetup(password: CharArray, confirmation: CharArray): SyncResult<BackupOperationHandle<Unit>> {
        val value = password.copyOf()
        val repeated = confirmation.copyOf()
        return start(BackupOperationType.PASSWORD_SETUP, { value.fill('\u0000'); repeated.fill('\u0000') }) {
            createBackupPassword(value, repeated)
        }
    }

    fun startPasswordUnlock(password: CharArray, expected: BackupFile? = null): SyncResult<BackupOperationHandle<Unit>> {
        val value = password.copyOf()
        return start(BackupOperationType.PASSWORD_SETUP, { value.fill('\u0000') }) {
            configurePassword(value, null, expected = expected)
        }
    }

    fun startPasswordRotation(old: CharArray, next: CharArray, confirmation: CharArray): SyncResult<BackupOperationHandle<BackupOutcome>> {
        val previous = old.copyOf()
        val password = next.copyOf()
        val repeated = confirmation.copyOf()
        return start(BackupOperationType.PASSWORD_ROTATION, {
            previous.fill('\u0000'); password.fill('\u0000'); repeated.fill('\u0000')
        }) { changeBackupPassword(previous, password, repeated) }
    }

    fun startPasswordReset(
        review: PasswordResetReview, value: CharArray, confirmation: CharArray,
    ): SyncResult<BackupOperationHandle<PasswordResetOutcome>> {
        val password = value.copyOf()
        val repeated = confirmation.copyOf()
        return start(BackupOperationType.PASSWORD_RESET, { password.fill('\u0000'); repeated.fill('\u0000') }) {
            confirmPasswordReset(review, password, repeated)
        }
    }

    fun startPasswordResetWithBiometrics(
        review: PasswordResetReview, value: CharArray, confirmation: CharArray,
        confirmed: Boolean, authorization: BiometricResetAuthorization,
    ): SyncResult<BackupOperationHandle<PasswordResetOutcome>> {
        if (!confirmed) return SyncResult.Failure(SyncError.INVALID_SELECTION)
        val password = value.copyOf()
        val repeated = confirmation.copyOf()
        return start(BackupOperationType.PASSWORD_RESET, { password.fill('\u0000'); repeated.fill('\u0000') }) {
            confirmPasswordResetWithBiometrics(review, password, repeated, confirmed, authorization)
        }
    }

    private fun <R> start(
        type: BackupOperationType, release: () -> Unit = {}, action: suspend () -> SyncResult<R>,
    ): SyncResult<BackupOperationHandle<R>> {
        val generation = connectionSession.value
        if (generation == null) {
            release()
            return SyncResult.Failure(SyncError.DISCONNECTED)
        }
        if (!isNetworkEligible(state.value.schedule.network)) {
            release()
            return SyncResult.Failure(SyncError.NETWORK)
        }
        val startEpoch = epoch.get()
        val item = operations.claim(type, generation, detached = true,
            authorized = { connectionSession.value == generation && epoch.get() == startEpoch })
        if (item == null) {
            release()
            return SyncResult.Failure(SyncError.BUSY)
        }
        return SyncResult.Success(operations.launch(item, { interrupted ->
            operations.requestCancellation(item.id, interrupted)
        }, release, action))
    }

    suspend fun enqueueSync(): SyncResult<Unit> = operation {
        val settings = requireSync()
        val binding = identity.binding() ?: fail(SyncError.DISCONNECTED)
        requireNoPasswordReset(binding)
        if (backupPasswordMissing(binding)) fail(SyncError.SETUP_REQUIRED)
        checkNetwork(settings.schedule.network)
        scheduler.enqueue(settings.schedule, binding.generation)
    }

    suspend fun abandonPendingUpload(): SyncResult<Unit> = withEngine { binding, engine ->
        engine.abandonPendingUpload()
        store.clearRotation(binding.account)
    }

    /** Auto-prompt only for empty-device restore, once per cloud revision within this connected session.
     * Manual review and explicit sync remain available regardless of this UI-only marker.
     */
    fun claimAutomaticRestoreOffer(file: BackupFile): Boolean {
        val current = state.value
        if (current.change?.decision != SyncDecision.RESTORE_AVAILABLE) return false
        return claimConnectionReview(file)
    }

    /** Claims a read-only review once its ticket is ready to present. */
    fun claimConnectionReview(file: BackupFile): Boolean {
        val generation = connectionSession.value ?: return false
        val current = state.value
        if (!current.enabled || current.connection.status != ConnectionStatus.VERIFIED ||
            current.change?.decision !in setOf(SyncDecision.RESTORE_AVAILABLE, SyncDecision.CONFLICT) ||
            current.change?.remote != file || resetting.value) return false
        val offer = generation to file
        return offeredRestore.getAndSet(offer) != offer && connectionSession.value == generation
    }

    fun hasOfferedConnectionReview(file: BackupFile): Boolean =
        connectionSession.value?.let { offeredRestore.get() == (it to file) } == true

    /** Whether the unlock marker was already claimed for this connection and revision. */
    fun hasOfferedConnectionUnlock(file: BackupFile): Boolean =
        connectionSession.value?.let { offeredUnlock.get() == (it to file) } == true

    fun claimConnectionUnlock(file: BackupFile): Boolean {
        val generation = connectionSession.value ?: return false
        val current = state.value
        if (!current.enabled || current.connection.status != ConnectionStatus.VERIFIED ||
            current.password != PasswordStatus.REQUIRED || lockedHead.value != file || resetting.value) return false
        val offer = generation to file
        return offeredUnlock.getAndSet(offer) != offer && connectionSession.value == generation
    }

    /** Dismiss only the exact prepared ticket, without changing sync history or data. */
    suspend fun dismissRestore(ticket: RestoreTicket) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (prepared?.ticket == ticket) clearPreview()
        }
    }

    /** Null uses the current account's saved password for encrypted files. An explicit password is temporary. */
    suspend fun previewRestore(file: BackupFile, password: CharArray? = null): SyncResult<RestoreTicket> =
        preparePreview(file, password, requireCurrent = false)

    /** A comparison review cannot silently become a restore of an older backup. */
    suspend fun previewCurrentRestore(file: BackupFile): SyncResult<RestoreTicket> =
        preparePreview(file, null, requireCurrent = true)

    /** Authenticate the current comparison review with a temporary, caller-owned password. */
    suspend fun previewCurrentRestore(file: BackupFile, password: CharArray): SyncResult<RestoreTicket> =
        preparePreview(file, password, requireCurrent = true)

    private suspend fun preparePreview(file: BackupFile, password: CharArray?, requireCurrent: Boolean): SyncResult<RestoreTicket> {
        val reviewedEpoch = epoch.get()
        return withEngine(reflectPasswordFailure = false, type = BackupOperationType.PREVIEW) { binding, engine ->
            clearPreview()
            val preview = when {
                requireCurrent && password != null -> engine.previewCurrent(file, password)
                requireCurrent -> engine.previewCurrent(file) { store.password(binding.account) }
                password != null -> engine.preview(file, password)
                else -> engine.previewWithSavedPassword(file) { store.password(binding.account) }
            }
            if (epoch.get() != reviewedEpoch) fail(SyncError.SESSION_CHANGED)
            prepared = preview
            preparedGeneration = binding.generation
            preparedEpoch = reviewedEpoch
            preview.ticket.also { ticket -> mutable.update { it.copy(restore = ticket) } }
        }
    }

    suspend fun restore(ticket: RestoreTicket, mode: RestoreMode): SyncResult<RestoreReport> =
        withEngine(type = BackupOperationType.RESTORE) { binding, engine ->
            val preview = prepared ?: fail(SyncError.INVALID_SELECTION)
            if (preview.ticket != ticket || preparedGeneration != binding.generation || preparedEpoch != epoch.get())
                fail(SyncError.INVALID_SELECTION)
            clearPreview()
            engine.restore(preview, mode).also { report ->
                val lastRestored = try { store.journal(binding.account).read().lastRestoredAt }
                    catch (_: SyncException) { null }
                mutable.update { it.copy(lastRestore = report,
                    change = if (report.localChangesPending) null else ChangeCheck(SyncDecision.CURRENT, ticket.file),
                    localDirty = report.localChangesPending, lastRestoredAt = lastRestored ?: it.lastRestoredAt) }
            }
        }

    /** Validate a proposed new password. Existing backup passwords are authenticated separately. */
    fun validateNewBackupPassword(password: CharArray): PasswordValidation =
        passwordPolicy.validate(password, config.minimumPasswordLength, weakPasswordTerms)

    suspend fun setBackupPassword(password: CharArray, confirmation: CharArray): SyncResult<Unit> =
        configurePassword(password, confirmation)

    /** Set a new password only. If the latest backup is encrypted, use [unlockBackupPassword]. */
    suspend fun createBackupPassword(password: CharArray, confirmation: CharArray): SyncResult<Unit> =
        configurePassword(password, confirmation, creationOnly = true)

    /** Verify and save the password of the latest encrypted backup without applying creation rules. */
    suspend fun unlockBackupPassword(password: CharArray): SyncResult<Unit> = configurePassword(password, null)

    /** Reject a password submission for a cloud revision that changed while the prompt was open. */
    suspend fun unlockBackupPassword(password: CharArray, expected: BackupFile): SyncResult<Unit> =
        configurePassword(password, null, expected = expected)

    /** Review the exact Dropbox revisions eligible for irreversible deletion. No files are changed. */
    suspend fun reviewPasswordReset(): SyncResult<PasswordResetReview> = operation(reflectPasswordFailure = false) { active ->
        val reviewedEpoch = epoch.get()
        if (!operations.options.isAuthorized()) fail(SyncError.SESSION_CHANGED)
        withPasswordResetEngine(active) { binding, engine ->
            resetReview = null
            if (store.rotationPending(binding.account)) fail(SyncError.PENDING_UPLOAD)
            val review = engine.reviewPasswordReset(store.passwordReset(binding.account))
            active()
            if (epoch.get() != reviewedEpoch) fail(SyncError.SESSION_CHANGED)
            PasswordResetReview(binding.name, binding.generation, review).also {
                resetReview = it
                resetReviewEpoch = reviewedEpoch
            }
        }
    }

    /**
     * Call only after explicit confirmation of the reviewed files and permanent loss of their contents.
     * For initial confirmation supply a new password twice. For a renewed review of an unfinished
     * reset, omit both values to continue with the already confirmed password.
     */
    suspend fun confirmPasswordReset(
        review: PasswordResetReview, password: CharArray? = null, confirmation: CharArray? = null,
    ): SyncResult<PasswordResetOutcome> = confirmReset(review, password, confirmation, null)

    fun biometricResetAvailability(activity: Activity, policy: BiometricResetPolicy?): BiometricResetAvailability =
        BackupBiometrics.availability(activity, policy, BiometricBackupScope.DROPBOX,
            config.passwordProtectionEnabled && connectionSession.value != null &&
                (state.value.password != PasswordStatus.NOT_CONFIGURED || state.value.backups.isNotEmpty() ||
                    state.value.change?.remote != null),
            state.value.busy || operations.blocks(null) || resetting.value)

    suspend fun authenticateBiometricReset(activity: Activity, policy: BiometricResetPolicy, host: BackupAuthorization,
        review: PasswordResetReview, title: String, cancelLabel: String): BiometricResetAuthentication =
        BackupBiometrics.authenticate(activity, policy, BiometricBackupScope.DROPBOX, host, this, review,
            config.passwordProtectionEnabled && (state.value.password != PasswordStatus.NOT_CONFIGURED ||
                review.state.reviewed.isNotEmpty()), state.value.busy || operations.blocks(null) || resetting.value,
            title, cancelLabel) { biometricReviewIsCurrent(review) }

    suspend fun confirmPasswordResetWithBiometrics(review: PasswordResetReview, password: CharArray,
        confirmation: CharArray, confirmed: Boolean, authorization: BiometricResetAuthorization): SyncResult<PasswordResetOutcome> {
        if (!confirmed) return SyncResult.Failure(SyncError.INVALID_SELECTION)
        return confirmReset(review, password, confirmation, authorization)
    }

    private fun biometricReviewIsCurrent(review: PasswordResetReview): Boolean =
        review === resetReview && resetReviewEpoch == epoch.get() && review.generation == connectionSession.value &&
            operations.options.isAuthorized() && isNetworkEligible(state.value.schedule.network)

    private suspend fun confirmReset(
        review: PasswordResetReview, password: CharArray?, confirmation: CharArray?, biometric: BiometricResetAuthorization?,
    ): SyncResult<PasswordResetOutcome> = operation(reflectPasswordFailure = false, type = BackupOperationType.PASSWORD_RESET) { active ->
        biometric?.check(this, review)
        val authorized = { active(); biometric?.host?.check(); Unit }
        withPasswordResetEngine(authorized) { binding, engine ->
            if (review !== resetReview || review.generation != binding.generation || resetReviewEpoch != epoch.get())
                fail(SyncError.INVALID_SELECTION)
            val account = binding.account
            val previous = store.passwordReset(account)
            if (biometric != null && previous != null) fail(SyncError.INVALID_SELECTION)
            if (store.rotationPending(account) || store.journal(account).read().pending != null) fail(SyncError.PENDING_UPLOAD)
            if (engine.list() != review.state.reviewed) fail(SyncError.REMOTE_CHANGED)
            if (previous == null) {
                if (password == null || confirmation == null) fail(SyncError.PASSWORD_POLICY)
                validatePassword(password, confirmation)
                store.saveResetPassword(account, password)
            } else if (password != null || confirmation != null) {
                fail(SyncError.INVALID_SELECTION)
            }
            try {
                active()
                if (biometric == null) store.savePasswordReset(account, review.state)
                else store.savePasswordReset(account, review.state) { replace ->
                    biometric.consume(this, review) { active(); replace() }
                }
            } catch (error: Exception) {
                if (biometric != null) store.discardUnacceptedResetPassword(account)
                throw error
            }
            resetReview = null
            resetting.value = true
            runPasswordReset(binding, engine, review.state, authorized, biometric?.host)
        }
    }

    /** Retry only the already-confirmed reset. A changed file list requires a new review. */
    suspend fun resumePasswordReset(): SyncResult<PasswordResetOutcome> = operation(reflectPasswordFailure = false, type = BackupOperationType.PASSWORD_RESET) { active ->
        withPasswordResetEngine(active) { binding, engine ->
            val state = store.passwordReset(binding.account) ?: fail(SyncError.INVALID_SELECTION)
            resetReview = null
            runPasswordReset(binding, engine, state, active)
        }
    }

    private suspend fun <R> withPasswordResetEngine(active: () -> Unit, block: suspend (Binding, BackupEngine<T>) -> R): R {
        val preferences = requireEnabled()
        if (!config.passwordProtectionEnabled) fail(SyncError.DISABLED)
        val binding = identity.binding() ?: fail(SyncError.DISCONNECTED)
        return withProviderEngine(binding, active, preferences.schedule.network) { block(binding, it) }
    }

    private suspend fun runPasswordReset(
        binding: Binding, engine: BackupEngine<T>, initial: PasswordResetState, active: () -> Unit,
        authorization: BackupAuthorization? = null,
    ): PasswordResetOutcome {
        val account = binding.account
        val password = store.resetPassword(account) ?: fail(SyncError.STORAGE)
        try {
            var state = initial
            val result = engine.resetPassword(state, password) { next ->
                store.savePasswordReset(account, next)
                state = next
            }
            active()
            if (authorization == null) store.savePassword(account, password)
            else store.saveGuardedPassword(account, password) { replace ->
                authorization.commit { active(); replace() }
            }
            store.setEncryptionPending(account, false)
            engine.finishPasswordReset(state)
            clearPreview()
            offeredRestore.set(null)
            store.clearPasswordReset(account)
            resetting.value = false
            publishPassword(binding)
            mutable.update { it.copy(change = null, localDirty = true, backups = state.reviewed,
                backupListStale = false, lastSuccessAt = store.journal(account).read().lastSuccessAt,
                lastAttemptAt = null, lastRestoredAt = null) }
            scheduler.configure(settings().schedule, binding.generation)
            return result
        } finally { password.fill('\u0000') }
    }

    private suspend fun configurePassword(
        password: CharArray, confirmation: CharArray?, creationOnly: Boolean = false, expected: BackupFile? = null,
    ): SyncResult<Unit> =
        withEngine(type = BackupOperationType.PASSWORD_SETUP) { binding, engine ->
            if (!config.passwordProtectionEnabled) fail(SyncError.DISABLED)
            if (confirmation != null && !passwordsEqual(password, confirmation)) fail(SyncError.PASSWORD_POLICY)
            if (!PasswordEnvelope.validNewPassword(password)) fail(SyncError.PASSWORD_POLICY)
            if (store.journal(binding.account).read().pending?.rotation == true) fail(SyncError.PENDING_UPLOAD)
            withPassword(binding) { old ->
                val latest = engine.list().firstOrNull()
                if (expected != null && latest != expected) fail(SyncError.REMOTE_CHANGED)
                val encrypted = latest != null && try {
                    engine.preview(latest, null)
                    false
                } catch (error: SyncException) {
                    if (error.error != SyncError.PASSWORD_REQUIRED) throw error
                    true
                }
                if (encrypted) {
                    if (creationOnly) fail(SyncError.PASSWORD_REQUIRED)
                    engine.preview(requireNotNull(latest), password)
                } else {
                    if (confirmation == null) fail(SyncError.INVALID_SELECTION)
                    if (old != null) fail(SyncError.PASSWORD_POLICY)
                    validatePassword(password, confirmation)
                }
                if ((creationOnly || expected != null) && engine.list().firstOrNull() != latest) fail(SyncError.REMOTE_CHANGED)
                store.setEncryptionPending(binding.account, !encrypted)
                store.savePassword(binding.account, password)
            }
            publishPassword(binding)
            val preferences = requireEnabled()
            if (preferences.schedule.frequency != BackupFrequency.OFF && store.encryptionPending(binding.account)) {
                checkNetwork(preferences.schedule.network)
                runSync(binding, engine, force = true)
            }
            Unit
        }

    suspend fun changeBackupPassword(old: CharArray, next: CharArray, confirmation: CharArray): SyncResult<BackupOutcome> =
        operation(type = BackupOperationType.PASSWORD_ROTATION) { active ->
            val preferences = requireEnabled()
            val binding = identity.binding() ?: fail(SyncError.DISCONNECTED)
            requireNoPasswordReset(binding)
            if (!config.passwordProtectionEnabled) fail(SyncError.DISABLED)
            validatePassword(next, confirmation)
            if (passwordsEqual(old, next)) fail(SyncError.PASSWORD_POLICY)
            withPassword(binding) { saved ->
                if (saved == null || !passwordsEqual(saved, old)) fail(SyncError.INCORRECT_PASSWORD_OR_TAMPERED)
            }
            if (store.journal(binding.account).read().pending != null) fail(SyncError.PENDING_UPLOAD)
            store.savePassword(binding.account, next, pending = true)
            publishPassword(binding)
            if (preferences.schedule.frequency == BackupFrequency.OFF) fail(SyncError.PENDING_UPLOAD)
            withProviderEngine(binding, active, preferences.schedule.network) { runSync(binding, it, force = true) }
        }

    internal suspend fun performWork(generation: String, automatic: Boolean): SyncResult<Unit> =
        performWork(generation, automatic, requestId = null, allowRetry = false)

    internal suspend fun performWork(generation: String, automatic: Boolean, requestId: String?,
        allowRetry: Boolean): SyncResult<Unit> = performWork(generation, automatic, requestId, allowRetry, workManagerId = null)

    internal suspend fun performWork(generation: String, automatic: Boolean, requestId: String?,
        allowRetry: Boolean, workManagerId: UUID?, workAttempt: Int? = null): SyncResult<Unit> = operation(worker = true) { active ->
        val binding = identity.binding()
        if (binding?.generation != generation) {
            operations.retireInvalidRecoveredWaits(binding?.generation)
            requestId?.let { operations.retireWaiting(it, generation) }
            if (automatic && binding != null && operations.options.isAuthorized()) {
                val current = settings()
                val schedule = if (current.enabled) current.schedule else current.schedule.copy(frequency = BackupFrequency.OFF)
                val clock = environment.scheduleClock()
                val window = latestScheduleWindow(schedule, clock)
                if (window != null && window >= current.selectedAt && window > handledWindow(current, binding)) {
                    if (isNetworkEligible(schedule.network) && !backupPasswordMissing(binding) &&
                        store.passwordReset(binding.account) == null) {
                        scheduler.configure(schedule, binding.generation,
                            maxOf(clock.toInstant().toEpochMilli(), current.providerRetryAt(binding.account)))
                    } else parkSchedule(current, binding, clock)
                } else scheduler.configure(schedule, binding.generation)
            }
            return@operation
        }
        val settings = settings()
        val clock = environment.scheduleClock()
        val window = if (automatic) latestScheduleWindow(settings.schedule, clock) else null
        fun retireAttempt() { requestId?.let { operations.retireWaiting(it, generation, workAttempt, window) } }
        // A queued worker may arrive after the user disables or changes the schedule.
        // Treat obsolete work as a no-op, not a failed Dropbox operation.
        if (!settings.enabled || settings.schedule.frequency == BackupFrequency.OFF) return@operation retireAttempt()
        if (automatic && settings.schedule.frequency == BackupFrequency.MANUAL) return@operation retireAttempt()
        try {
            requireNoPasswordReset(binding)
        } catch (failure: SyncException) {
            retireAttempt()
            if (automatic) parkSchedule(settings, binding, clock)
            throw failure
        }
        if (automatic && (window == null || window <= handledWindow(settings, binding) || window < settings.selectedAt)) {
            retireAttempt()
            scheduler.configure(settings.schedule, binding.generation)
            return@operation
        }
        val retryId = requestId?.let { scheduledBackupOperationId(it, generation, window) }
        val cancellationKey = requestId?.let { "cancelled-$it" }
        fun retryCancelled() = retryId != null && workerCancellations.getString(cancellationKey, null) == retryId
        suspend fun skipCancelledRetry() {
            retireAttempt()
            if (window != null) {
                writeSettings(settings.copy(window = window))
                scheduler.configure(settings.schedule, generation)
            }
        }
        if (retryCancelled()) return@operation skipCancelledRetry()
        if (backupPasswordMissing(binding)) {
            retireAttempt()
            if (automatic) parkSchedule(settings, binding, clock)
            fail(SyncError.SETUP_REQUIRED)
        }
        if (!operations.options.isAuthorized()) {
            retireAttempt()
            if (automatic) parkSchedule(settings, binding, clock)
            fail(SyncError.SESSION_CHANGED)
        }
        val ownerEpoch = epoch.get()
        active()
        // The engine mutex protects this verified persisted binding until the worker exits.
        // Do not rely on a screen's connection state being published on cold start.
        var retainedUpload: String? = null
        val tracked = operations.claim(BackupOperationType.SCHEDULED_BACKUP, generation, detached = false,
            authorized = { epoch.get() == ownerEpoch }, retryId = retryId, recordCancellation = retryId?.let { id ->
                { waiting ->
                    val edit = workerCancellations.edit().putString(cancellationKey, id)
                    if (waiting) retainedUpload?.let { edit.putString("upload-${binding.account}", it) }
                    edit.apply()
                }
            }, scheduledRetry = requestId?.let {
                val deadline = window?.let { SyncPolicy.nextWindow(settings.schedule, clock)?.toInstant()?.toEpochMilli() }
                val work = if (workManagerId != null && workAttempt != null)
                    WaitingWork(workManagerId, workAttempt + 1, window, deadline,
                        waitingScheduleRevision(requireNotNull(retryId), settings.selectedAt)) else null
                ScheduledRetry(it, deadline, workManagerId?.let { request ->
                    { if (work != null) scheduler.awaitWaitEnd(work) else scheduler.awaitWorkEnd(request) }
                }, work)
            }, mayClaim = { !retryCancelled() })
        if (tracked == null) {
            if (retryCancelled()) return@operation skipCancelledRetry()
            fail(SyncError.BUSY)
        }
        engineOperation = tracked
        operations.observeScheduled(tracked) { interrupted ->
            operations.requestCancellation(tracked.id, interrupted)
        }
        var outcome: SyncResult<Unit>? = null
        var backup: BackupOutcome? = null
        val workerActive = {
            active()
            val authorized = tracked.options.isAuthorized()
            if (tracked.cancellationRequested) fail(SyncError.AUTHORIZATION_CANCELLED)
            if (!authorized) fail(SyncError.SESSION_CHANGED)
        }
        try {
            workerActive()
            val result = withProviderEngine(binding, workerActive, settings.schedule.network) { engine ->
                engine.mayResumePendingUpload = { pending ->
                    workerCancellations.getString("upload-${binding.account}", null) != cancelledUploadKey(pending)
                }
                runSync(binding, engine)
            }
            backup = result
            if (window != null) {
                if (result.check.decision == SyncDecision.UPLOAD) {
                    scheduler.configure(settings.schedule, binding.generation,
                        nextAttemptAt = System.currentTimeMillis() + 15 * 60 * 1000)
                } else {
                    writeSettings(settings().copy(window = window))
                    scheduler.configure(settings.schedule, binding.generation)
                }
            }
            outcome = SyncResult.Success(Unit)
        } catch (failure: SyncException) {
            val error = if (tracked.cancellationRequested && !tracked.interrupted)
                SyncException(SyncError.AUTHORIZATION_CANCELLED) else failure
            outcome = SyncResult.Failure(error.error, error.retryAfterMillis)
            val retryable = error.error in retryableErrors
            val exhausted = retryable && workManagerId != null && !allowRetry
            if (window != null && (exhausted && error.error == SyncError.NETWORK &&
                    !isNetworkEligible(settings.schedule.network) || error.error == SyncError.SESSION_CHANGED &&
                    !operations.options.isAuthorized())) {
                parkSchedule(settings, binding, clock)
            } else if (window != null && (!retryable || exhausted) && error.error != SyncError.SESSION_CHANGED) {
                val current = settings()
                writeSettings(current.copy(window = window))
                scheduler.configure(current.schedule, binding.generation)
            } else if (automatic && retryable) {
                scheduler.configure(settings.schedule, binding.generation, retrying = true)
            }
        } finally {
            try {
                if (tracked.uploadStarted) {
                    retainedUpload = store.journal(binding.account).read().pending?.let(::cancelledUploadKey)
                }
            } finally {
                val noticeOutcome = if (outcome is SyncResult.Success) SyncResult.Success(requireNotNull(backup)) else outcome
                operations.finish(tracked, noticeOutcome, review = backup?.check?.decision in
                    setOf(SyncDecision.RESTORE_AVAILABLE, SyncDecision.CONFLICT), scheduledRetry = allowRetry && retryId != null &&
                    (outcome as? SyncResult.Failure)?.error in retryableErrors)
            }
        }
        (outcome as? SyncResult.Failure)?.let {
            // Cancellation can arrive while the retryable failure is being finalized.
            if (tracked.cancellationRequested && !tracked.interrupted) fail(SyncError.AUTHORIZATION_CANCELLED)
            throw SyncException(it.error, it.retryAfterMillis)
        }
    }

    private fun isCurrentWaitingWork(operationId: String, work: WaitingWork): Boolean {
        if (!config.enabled || !operations.options.isAuthorized()) return false
        val binding = identity.binding() ?: return false
        if (!work.matchesGeneration(operationId, binding.generation) ||
            workerCancellations.getString("cancelled-${work.requestId}", null) == operationId ||
            store.passwordReset(binding.account) != null) return false
        val saved = store.readSettings() ?: return false
        if (!saved.enabled || saved.schedule.frequency == BackupFrequency.OFF ||
            work.scheduleRevision != waitingScheduleRevision(operationId, saved.selectedAt)) return false
        val window = work.window ?: return true
        return window > handledWindow(saved, binding) && window >= saved.selectedAt &&
            window == latestScheduleWindow(saved.schedule, environment.scheduleClock())
    }

    private fun cancelledUploadKey(pending: PendingBackup) = sha256("${pending.path}/${pending.hash}")

    private fun pauseCancelledUpload(item: RunningBackup) {
        if (!item.cancellationRequested || item.interrupted || !item.uploadStarted) return
        val account = identity.binding()?.account ?: return
        val pending = store.journal(account).read().pending ?: return
        workerCancellations.edit().putString("upload-$account", cancelledUploadKey(pending)).apply()
    }

    internal suspend fun clockChanged() {
        val coroutine = currentCoroutineContext()
        lock.withLock {
            migratePreviousScope { coroutine.ensureActive() }
            val current = settings()
            val binding = identity.binding()
            if (current.enabled && binding != null) {
                val clock = environment.scheduleClock()
                val now = clock.toInstant().toEpochMilli()
                operations.retireObsoleteScheduleWindow(latestScheduleWindow(current.schedule, clock), now)
                val adjusted = if (current.window > now || current.selectedAt > now)
                    current.copy(window = current.window.takeIf { it <= now } ?: 0, selectedAt = now) else current
                if (adjusted != current) writeSettings(adjusted)
                reconcileSchedule(adjusted, binding, clockChanged = true) { coroutine.ensureActive() }
            }
        }
    }

    private suspend fun synchronize(force: Boolean = false, chooseLocal: ConflictTicket? = null): SyncResult<BackupOutcome> =
        operation(type = when {
            chooseLocal != null -> BackupOperationType.KEEP_LOCAL
            force -> BackupOperationType.FORCED_BACKUP
            else -> BackupOperationType.SYNC
        }) { active ->
            val settings = requireSync()
            val binding = identity.binding() ?: fail(SyncError.DISCONNECTED)
            requireNoPasswordReset(binding)
            if (backupPasswordMissing(binding)) fail(SyncError.SETUP_REQUIRED)
            checkNetwork(settings.schedule.network)
            if (chooseLocal != null && state.value.change?.conflict !== chooseLocal) fail(SyncError.INVALID_SELECTION)
            withProviderEngine(binding, active, settings.schedule.network) { runSync(binding, it, chooseLocal, force) }
        }

    private inner class ProviderBackoff(private val account: String) {
        private var deadline = settings().providerRetryAt(account)

        fun remaining(): Long = (deadline - environment.now()).coerceAtLeast(0L)

        fun check() {
            val remaining = remaining()
            if (remaining > 0) throw SyncException(SyncError.RATE_LIMITED, remaining)
        }

        fun recordRetryAfter(delay: Long): Long {
            val receivedAt = environment.now()
            val current = settings()
            val next = current.withProviderDelay(account, receivedAt, delay)
            if (next != current) writeSettings(next)
            deadline = next.retryAt
            return deadline - receivedAt
        }
    }

    private inline fun <R> respectingProviderBackoff(binding: Binding, action: (ProviderBackoff) -> R): R {
        val backoff = ProviderBackoff(binding.account)
        backoff.check()
        // The SDK boundary records retry-after before an engine catch can consume it.
        if (demonstration == null) return action(backoff)
        try {
            return action(backoff)
        } catch (error: SyncException) {
            if (error.error == SyncError.RATE_LIMITED && error.retryAfterMillis != null) {
                throw SyncException(error.error, backoff.recordRetryAfter(requireNotNull(error.retryAfterMillis)))
            }
            throw error
        }
    }

    private suspend fun <R> withEngine(
        reflectPasswordFailure: Boolean = true,
        type: BackupOperationType? = null,
        block: suspend (Binding, BackupEngine<T>) -> R,
    ): SyncResult<R> = operation(reflectPasswordFailure, type) { active ->
        requireEnabled()
        val binding = identity.binding() ?: fail(SyncError.DISCONNECTED)
        requireNoPasswordReset(binding)
        withProviderEngine(binding, active, settings().schedule.network) { block(binding, it) }
    }

    private inline fun <R> withProviderEngine(
        binding: Binding, noinline active: () -> Unit, network: BackupNetwork, block: (BackupEngine<T>) -> R,
    ): R {
        checkNetwork(network)
        return respectingProviderBackoff(binding) { backoff -> block(engine(binding, active, network, backoff)) }
    }

    private fun engine(binding: Binding, active: () -> Unit, network: BackupNetwork, backoff: ProviderBackoff): BackupEngine<T> {
        val operation = engineOperation
        val client = verifiedClient(binding, backoff)
        active()
        val preferences = readBackupPreferences()
        val effective = config.copy(maxBackupBytes = preferences.maxBackupBytes, retentionCount = preferences.retentionCount)
        val protectionLimit = minOf(effective.effectiveMaxBackupBytes, DropboxSyncConfig.MAX_BYTES)
        val remoteActive = { active(); checkNetwork(network) }
        return BackupEngine(effective, adapter, demonstration ?: DropboxRemote(checkNotNull(client), effective, remoteActive,
            beforeUpload = { checkNetwork(network) }, previousNames = previousNames,
            privateDirectory = temporaryDirectory,
            progress = {
                transfers.value = it
                operations.phase(operation, it.stage, it)
            },
            recoveryDirectory = java.io.File(context.noBackupFilesDir, "ar-upload-" + sha256(datasetScope + binding.account)),
            recoveryStore = store, account = binding.account,
            checkBackoff = backoff::check, recordRetryAfter = backoff::recordRetryAfter),
            store.journal(binding.account), AndroidProtection(protectionLimit), active) { stage ->
            transfers.value = null
            mutable.update { it.copy(stage = stage) }
            operations.phase(operation, stage)
            active()
        }.also { it.onPayloadStage = { stage -> operations.payload(operation, stage) } }
    }

    suspend fun backupPreferences(): SyncResult<BackupPreferences> = operation { readBackupPreferences() }

    suspend fun setBackupSizeLimit(bytes: Long?): SyncResult<BackupPreferences> = operation {
        if (!preferencePolicy.allowSizeChanges) fail(SyncError.DISABLED)
        val value = bytes?.takeIf { it > 0 }
        if (preferencePolicy.hardMaxBackupBytes?.let { value == null || value > it } == true)
            fail(SyncError.INVALID_SELECTION)
        val record = store.read("backup-preferences") ?: JSONObject()
        store.write("backup-preferences", record.put("bytes", value ?: 0L))
        readBackupPreferences()
    }

    /** Confirmation authorizes future cleanup after a verified upload. This method never runs cleanup. */
    suspend fun setBackupRetention(count: Int?, confirmCleanup: Boolean = false): SyncResult<BackupPreferences> = operation {
        if (!config.retentionEnabled || !preferencePolicy.allowRetentionChanges) fail(SyncError.DISABLED)
        val value = count?.takeIf { it > 0 }
        val current = readBackupPreferences().retentionCount
        if (preferencePolicy.hardMaxRetentionCount?.let { value == null || value > it } == true ||
            (value != null && (current == null || value < current) && !confirmCleanup))
            fail(SyncError.INVALID_SELECTION)
        val record = store.read("backup-preferences") ?: JSONObject()
        store.write("backup-preferences", record.put("retention", value ?: 0))
        readBackupPreferences()
    }

    private fun readBackupPreferences(): BackupPreferences {
        val retentionEditable = config.retentionEnabled && preferencePolicy.allowRetentionChanges
        val record = if (preferencePolicy.allowSizeChanges || retentionEditable) store.read("backup-preferences") else null
        val size = if (preferencePolicy.allowSizeChanges && record?.has("bytes") == true) record.getLong("bytes")
            else config.maxBackupBytes
        val retention = if (retentionEditable && record?.has("retention") == true)
            record.getInt("retention") else config.retentionCount
        val bytes = size?.takeIf { it > 0 }
        val count = retention?.takeIf { it > 0 }
        return BackupPreferences(
            preferencePolicy.hardMaxBackupBytes?.let { minOf(bytes ?: it, it) } ?: bytes,
            preferencePolicy.hardMaxRetentionCount?.let { minOf(count ?: it, it) } ?: count,
        )
    }

    private fun checkNetwork(network: BackupNetwork) {
        if (!isNetworkEligible(network)) fail(SyncError.NETWORK)
    }

    private suspend fun runSync(
        binding: Binding, engine: BackupEngine<T>, choice: ConflictTicket? = null, force: Boolean = false,
    ): BackupOutcome = withPassword(binding) { current ->
        val account = binding.account
        val attempted = System.currentTimeMillis()
        val journal = store.journal(account)
        journal.write(journal.read().copy(lastAttemptAt = attempted))
        mutable.update { it.copy(lastAttemptAt = attempted) }
        val candidate = store.password(account, pending = true)
        val wasRotating = store.journal(account).read().pending?.rotation == true
        if (!wasRotating && current != null && candidate?.let { passwordsEqual(current, it) } == true) {
            candidate?.fill('\u0000')
            store.clearRotation(account)
        }
        val next = store.password(account, pending = true)
        candidate?.fill('\u0000')
        var committed = false
        try {
            val result = engine.sync(current, choice, force || (next != null && !wasRotating) ||
                (current != null && store.encryptionPending(account)),
                newPassword = next.takeUnless { wasRotating }, pendingPassword = next,
                commitPassword = next?.let { candidate -> {
                    store.savePassword(account, candidate)
                    committed = true
                } })
            if (committed) store.clearRotation(account)
            if ((current != null || committed) && result.uploaded != null) store.setEncryptionPending(account, false)
            publishPassword(binding)
            publishOutcome(binding, result)
            // Refresh visible metadata after upload/cleanup; do not turn a verified backup
            // into a failed sync solely because the subsequent listing could not be refreshed.
            try {
                val files = engine.list()
                mutable.update { it.copy(backups = files, backupListStale = false) }
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (_: Exception) { mutable.update { it.copy(backupListStale = true) } }
            if (next != null && !committed) fail(SyncError.PENDING_UPLOAD)
            result
        } finally {
            next?.fill('\u0000')
        }
    }

    private fun publishPassword(binding: Binding) {
        val account = binding.account
        val status = when {
            store.rotationPending(account) -> PasswordStatus.ROTATION_PENDING
            store.encryptionPending(account) && withPassword(binding) { it != null } -> PasswordStatus.ENCRYPTION_PENDING
            withPassword(binding) { it != null } -> PasswordStatus.READY
            else -> PasswordStatus.NOT_CONFIGURED
        }
        mutable.update { it.copy(password = status) }
    }

    private fun verifiedClient(binding: Binding, backoff: ProviderBackoff): DbxClientV2? {
        if (demonstration != null) return null
        val credential = binding.credential ?: fail(SyncError.AUTHORIZATION_REQUIRED)
        val client = client(credential)
        val account = provider(backoff::recordRetryAfter) { client.users().currentAccount }
        if (sha256(account.accountId) != binding.account) fail(SyncError.SESSION_CHANGED)
        return client
    }

    private fun verify(credential: Credential): Binding {
        if (credential.access.isBlank() || credential.refresh.isBlank()) fail(SyncError.AUTHORIZATION_REQUIRED)
        val account = provider { client(credential).users().currentAccount }
        return Binding(credential, sha256(account.accountId), account.name.displayName, generation())
    }

    private suspend fun activate(binding: Binding) {
        offeredRestore.set(null)
        scheduler.cancelAll()
        val old = identity.binding()
        val current = settings()
        identity.saveBinding(binding)
        publishConnection(binding)
        val retryAccount = current.retryAccount ?: old?.account
        writeSettings(current.copy(selectedAt = System.currentTimeMillis(), window = 0,
            retryAt = if (retryAccount == null) 0 else current.retryAt, retryAccount = retryAccount))
        scheduler.configure(current.schedule, binding.generation)
    }

    private fun client(credential: Credential) =
        environment.client?.invoke(credential) ?: sdkClient(appId, config.appKey, credential)

    private fun restoreConnectionAfterAuthorization() {
        val binding = identity.binding()
        if (binding == null || binding.generation == connectionSession.value) publishConnection(binding)
        else {
            publishConnection(null, ConnectionStatus.UNVERIFIED)
            recoverColdConnection()
        }
    }

    private fun publishConnection(binding: Binding?, unavailable: ConnectionStatus = ConnectionStatus.DISCONNECTED) {
        if (binding != null || unavailable in setOf(ConnectionStatus.DISCONNECTED, ConnectionStatus.REAUTHORIZATION_REQUIRED)) {
            operations.retireInvalidRecoveredWaits(binding?.generation)
        }
        if (connectionSession.value != binding?.generation) {
            offeredRestore.set(null)
            offeredUnlock.set(null)
            operations.clearRestoreNotices()
        }
        lockedHead.value = null
        clearPreview()
        resetReview = null
        resetting.value = binding?.let { store.passwordReset(it.account) != null } == true
        val status = binding?.let { withPassword(it) { password -> password != null } } ?: false
        val history = binding?.let { store.journal(it.account).read() }
        mutable.update {
            it.copy(connection = if (binding == null) ConnectionState(unavailable) else ConnectionState(ConnectionStatus.VERIFIED, binding.name),
                backups = emptyList(), backupListStale = false, change = null, lastRestore = null, lastSuccessAt = history?.lastSuccessAt,
                lastAttemptAt = history?.lastAttemptAt, lastRestoredAt = history?.lastRestoredAt,
                password = if (status) PasswordStatus.READY else PasswordStatus.NOT_CONFIGURED)
        }
        if (binding != null) publishPassword(binding)
        connectionSession.value = binding?.generation
    }

    private fun publishOutcome(binding: Binding, outcome: BackupOutcome): BackupOutcome {
        val last = store.journal(binding.account).read().lastSuccessAt
        mutable.update {
            it.copy(change = outcome.check, lastSuccessAt = last,
                localDirty = outcome.check.decision != SyncDecision.CURRENT,
                diagnostic = outcome.cleanupWarning?.let { error ->
                    SyncDiagnostic(SyncStage.RETENTION, error, System.currentTimeMillis())
                })
        }
        return outcome
    }

    private fun clearPreview() {
        prepared = null
        preparedGeneration = null
        preparedEpoch = null
        mutable.update { it.copy(restore = null) }
    }

    private fun scheduleCancellationKey(settings: SavedSettings, binding: Binding) =
        "schedule-${sha256("${binding.generation}/${settings.selectedAt}/${settings.schedule}")}"

    private fun handledWindow(settings: SavedSettings, binding: Binding): Long =
        maxOf(settings.window, workerCancellations.getLong(scheduleCancellationKey(settings, binding), 0))

    private suspend fun reconcileSchedule(settings: SavedSettings, binding: Binding,
        clockChanged: Boolean = false, active: () -> Unit) {
        val clock = environment.scheduleClock()
        val now = clock.toInstant().toEpochMilli()
        val schedule = if (settings.enabled) settings.schedule else settings.schedule.copy(frequency = BackupFrequency.OFF)
        val window = latestScheduleWindow(schedule, clock)?.takeIf {
            it >= settings.selectedAt && it > handledWindow(settings, binding)
        }
        val ready = operations.options.isAuthorized() &&
            !backupPasswordMissing(binding) && store.passwordReset(binding.account) == null
        val nextAttemptAt = window?.takeIf { ready }?.let { maxOf(now, settings.providerRetryAt(binding.account)) }
        scheduler.reconcile(schedule, binding.generation, now, window, nextAttemptAt, isNetworkEligible(schedule.network),
            active = {
                active()
                if (!operations.options.isAuthorized() || identity.binding()?.generation != binding.generation)
                    fail(SyncError.SESSION_CHANGED)
            }, clockChanged = clockChanged)
    }

    private suspend fun parkSchedule(settings: SavedSettings, binding: Binding, clock: ZonedDateTime) {
        val next = SyncPolicy.nextWindow(settings.schedule, clock) ?: return
        val checkAt = minOf(next.toInstant().toEpochMilli(), clock.plusHours(1).toInstant().toEpochMilli())
        scheduler.configure(settings.schedule, binding.generation, maxOf(checkAt, settings.providerRetryAt(binding.account)),
            waitingForPrerequisite = true)
    }

    private suspend fun clearAuthorization() {
        oauthLock.withLock {
            if (oauthStore.read("pending")?.optString("owner") == workId) {
                oauthStore.write("pending", JSONObject())
            }
        }
    }

    private fun validatePassword(password: CharArray, confirmation: CharArray) {
        if (!validateNewBackupPassword(password).isValid || !passwordsEqual(password, confirmation)) fail(SyncError.PASSWORD_POLICY)
    }

    private inline fun <R> withPassword(binding: Binding, block: (CharArray?) -> R): R {
        val password = store.password(binding.account)
        try {
            return block(password)
        } finally {
            password?.fill('\u0000')
        }
    }

    private fun requireEnabled(): SavedSettings = settings().also { if (!it.enabled) fail(SyncError.DISABLED) }
    private fun requireNoPasswordReset(binding: Binding) {
        if (store.passwordReset(binding.account) != null) fail(SyncError.PENDING_UPLOAD)
    }
    private fun backupPasswordMissing(binding: Binding): Boolean =
        config.passwordProtectionEnabled && withPassword(binding) { it == null }
    private fun requireSync(): SavedSettings = requireEnabled().also {
        if (it.schedule.frequency == BackupFrequency.OFF) fail(SyncError.DISABLED)
    }

    private fun settings(): SavedSettings {
        val value = store.readSettings() ?: SavedSettings(config.enabled, config.initialSchedule).also(::writeSettings)
        return value.copy(enabled = config.enabled && value.enabled).also { observed ->
            mutable.update { it.copy(enabled = observed.enabled, schedule = observed.schedule) }
        }
    }

    private fun writeSettings(settings: SavedSettings) {
        store.writeSettings(settings)
        mutable.update { it.copy(enabled = settings.enabled, schedule = settings.schedule) }
    }

    private suspend fun <R> operation(
        reflectPasswordFailure: Boolean = true,
        type: BackupOperationType? = null,
        invalidate: Boolean = false,
        worker: Boolean = false,
        action: suspend (() -> Unit) -> R,
    ): SyncResult<R> {
        val token = epoch.get()
        val detached = currentCoroutineContext()[RunningBackup]
        if (!invalidate && operations.blocks(detached, worker)) return SyncResult.Failure(SyncError.BUSY)
        val tracked = detached ?: type?.let {
            operations.claim(it, connectionSession.value, detached = false) ?: return SyncResult.Failure(SyncError.BUSY)
        }
        return try {
            withContext(Dispatchers.IO) {
                lock.withLock {
                    if (!invalidate && operations.blocks(tracked, worker)) return@withLock SyncResult.Failure(SyncError.BUSY)
                    engineOperation = tracked
                    val coroutine = currentCoroutineContext()
                    val active = {
                        coroutine.ensureActive()
                        if (token != epoch.get()) fail(SyncError.SESSION_CHANGED)
                        if (tracked?.cancellationRequested == true) fail(SyncError.AUTHORIZATION_CANCELLED)
                        if (detached != null && (detached.generation != connectionSession.value || !detached.options.isAuthorized())) {
                            fail(SyncError.SESSION_CHANGED)
                        }
                        if (detached == null && type in setOf(BackupOperationType.PREVIEW, BackupOperationType.RESTORE,
                                BackupOperationType.PASSWORD_RESET) && !operations.options.isAuthorized()) fail(SyncError.SESSION_CHANGED)
                    }
                    mutable.update { it.copy(busy = true, diagnostic = null, lastRestore = null) }
                    var outcome: SyncResult<R>? = null
                    try {
                        active()
                        migratePreviousScope(active)
                        SyncResult.Success(action(active)).also { outcome = it }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: BackupAuthorizationRevoked) {
                        failure(SyncException(SyncError.AUTHORIZATION_CANCELLED), reflectPasswordFailure).also { outcome = it }
                    } catch (error: SyncException) {
                        if (error.error == SyncError.AUTHORIZATION_REQUIRED) synchronized(connectionPublication) {
                            if (token == epoch.get() && operations.options.isAuthorized()) {
                                scheduler.cancelAll()
                                publishConnection(null, ConnectionStatus.REAUTHORIZATION_REQUIRED)
                            }
                        }
                        failure(error, reflectPasswordFailure).also { outcome = it }
                    } catch (error: Exception) {
                        // Do not log exception messages, payloads, paths or tokens.
                        Log.w("ARDropboxSync", "Operation failed at ${state.value.stage}: ${error.javaClass.simpleName}")
                        failure(SyncException(SyncError.UNEXPECTED), reflectPasswordFailure).also { outcome = it }
                    } finally {
                        try {
                            engineOperation?.let(::pauseCancelledUpload)
                        } catch (_: SyncException) {
                            // The durable engine receipt still protects the ambiguous commit.
                        } finally {
                            transfers.value = null
                            mutable.update { it.copy(busy = false, stage = SyncStage.IDLE) }
                            engineOperation = null
                            if (detached == null && tracked != null) operations.finish(tracked, outcome)
                        }
                    }
                }
            }
        } finally {
            // Also release a claim if its caller was cancelled while waiting on initialization.
            if (detached == null && tracked != null) operations.finish(tracked, null)
        }
    }

    private fun failure(error: SyncException, reflectPasswordFailure: Boolean): SyncResult.Failure {
        mutable.update {
            it.copy(diagnostic = SyncDiagnostic(it.stage, error.error, System.currentTimeMillis()),
                password = if (reflectPasswordFailure && error.error in passwordErrors) PasswordStatus.REQUIRED else it.password)
        }
        return SyncResult.Failure(error.error, error.retryAfterMillis)
    }

    companion object {
        private val passwordErrors = setOf(SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED)
        const val ARDS_V1_OVERHEAD_BYTES = PasswordEnvelope.V1_OVERHEAD_BYTES
        internal val retryableErrors = setOf(SyncError.NETWORK, SyncError.RATE_LIMITED, SyncError.LOCAL_CHANGED)
        private val oauthLock = Mutex()
        internal val instances = ConcurrentHashMap<String, DropboxSync<*>>()
        private val namespaces = mutableSetOf<String>()

        @Synchronized
        fun <T : Any> initialize(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
        ): DropboxSync<T> = initializeWithPreferences(context, config, adapter, BackupPreferencePolicy(),
            legacy, demonstrationRemote, previousNames)

        @Synchronized
        fun <T : Any> initializeWithPreferences(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            preferencePolicy: BackupPreferencePolicy,
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
        ): DropboxSync<T> = initializeWithPasswordPolicy(context, config, adapter, PasswordPolicy(),
            preferencePolicy, legacy, demonstrationRemote, previousNames)

        @Synchronized
        fun <T : Any> initializeWithPasswordPolicy(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            passwordPolicy: PasswordPolicy,
            preferencePolicy: BackupPreferencePolicy = BackupPreferencePolicy(),
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
        ): DropboxSync<T> = initializeWithPasswordPolicy(context, config, adapter, passwordPolicy, emptySet(),
            preferencePolicy, legacy, demonstrationRemote, previousNames)

        @Synchronized
        fun <T : Any> initializeWithPasswordPolicy(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            passwordPolicy: PasswordPolicy,
            weakPasswordTerms: Set<String>,
            preferencePolicy: BackupPreferencePolicy = BackupPreferencePolicy(),
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
        ): DropboxSync<T> = initializeInstance(context, config, adapter, passwordPolicy, weakPasswordTerms,
            preferencePolicy, legacy, demonstrationRemote, previousNames)

        @Synchronized
        internal fun <T : Any> initializeInstance(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            passwordPolicy: PasswordPolicy = PasswordPolicy(),
            weakPasswordTerms: Set<String> = emptySet(),
            preferencePolicy: BackupPreferencePolicy = BackupPreferencePolicy(),
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
            startConnectionRefresh: Boolean = true,
        ): DropboxSync<T> = initializeWithEnvironment(context, config, adapter, null,
            passwordPolicy, weakPasswordTerms, preferencePolicy, legacy, demonstrationRemote, previousNames, startConnectionRefresh)

        @Synchronized
        internal fun <T : Any> initializeWithEnvironment(
            context: Context,
            config: DropboxSyncConfig,
            adapter: BackupDataAdapter<T>,
            environment: DropboxSyncEnvironment?,
            passwordPolicy: PasswordPolicy = PasswordPolicy(),
            weakPasswordTerms: Set<String> = emptySet(),
            preferencePolicy: BackupPreferencePolicy = BackupPreferencePolicy(),
            legacy: LegacyStorageMapping? = null,
            demonstrationRemote: BackupRemote? = null,
            previousNames: PreviousBackupNaming? = null,
            startConnectionRefresh: Boolean = true,
        ): DropboxSync<T> {
            passwordPolicy.checkCompatibility(config.minimumPasswordLength)
            val terms = java.util.Collections.unmodifiableSet(LinkedHashSet(weakPasswordTerms))
            val app = context.applicationContext
            require(config.applicationId == null || config.applicationId == app.packageName)
            val namespace = app.packageName + "/" + config.storageNamespace + if (demonstrationRemote == null) "/live" else "/demo"
            check(namespaces.add(namespace)) { "Initialize each Dropbox Sync namespace only once per process" }
            val workId = sha256(listOf(namespace, config.appKey, config.dropboxDirectory, config.backupFilePrefix,
                config.backupFileExtension).joinToString("\u0000"))
            val identityId = sha256(listOf("auth-v2", namespace, config.appKey).joinToString("\u0000"))
            val datasetId = sha256(listOf("dataset-v2", identityId, config.dropboxDirectory.lowercase(java.util.Locale.ROOT))
                .joinToString("\u0000"))
            val priorScope = if (previousNames == null) workId else sha256(listOf(namespace, config.appKey,
                config.dropboxDirectory, previousNames.prefix, previousNames.extension).joinToString("\u0000"))
            val worker = sha256("work-v2/" + workId)
            val sync = if (environment == null)
                DropboxSync(app, config, adapter, legacy, demonstrationRemote, worker, identityId,
                    datasetId, priorScope, previousNames, preferencePolicy, passwordPolicy, terms)
            else
                DropboxSync(app, config, adapter, legacy, demonstrationRemote, worker, identityId,
                    datasetId, priorScope, previousNames, preferencePolicy, passwordPolicy, terms, environment)
            return sync.also {
                instances[worker] = it
                if (startConnectionRefresh) it.observeAutomaticRecovery()
            }
        }

        private fun generation() = UUID.randomUUID().toString()
        private fun fail(error: SyncError): Nothing = throw SyncException(error)
    }
}
