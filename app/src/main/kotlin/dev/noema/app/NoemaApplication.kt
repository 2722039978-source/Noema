package dev.noema.app

import android.app.Application
import dev.noema.agent.ModelDestinationPolicy
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.AndroidWorkspaceStore
import dev.noema.storage.CuaAuditEntity
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialStatus
import dev.noema.storage.NoemaDatabase
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.ReadOnlyModelProfiles
import dev.noema.storage.RoomMemoryBlockStore
import dev.noema.storage.RoomPersistentSessionStore
import dev.noema.device.AndroidCalendarPort
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class NoemaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        taskForeground = TaskForegroundHost(this, applicationScope,
            ownsInteractiveTurn = { flavorHost.ownsInteractiveTurn(it) })
        UserTaskForegroundService.clearStaleApprovalNotices(this)
        applicationScope.launch(Dispatchers.IO) { CameraPhoto.clearStale(this@NoemaApplication) }
    }

    private val applicationScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val database by lazy { NoemaDatabase.open(this) }
    internal val memoryBlocks by lazy { RoomMemoryBlockStore(database) }
    internal val workspaceAuthorization by lazy {
        WorkspaceTurnAuthorization(getSharedPreferences("noema-managed-bindings", MODE_PRIVATE))
    }
    internal val workspaces by lazy {
        AndroidWorkspaceStore(this, database).also { store ->
            applicationScope.launch {
                store.ensureDefaultManaged()
                store.recoverInterruptedWorkspaceOperations()
            }
        }
    }
    internal val persistentSessions by lazy { RoomPersistentSessionStore(database, workspaces) }
    internal val credentials by lazy { AndroidCredentialStore(this) }
    internal val artifacts by lazy { PersistentArtifactRepository(this, database, ::verifyDeliveredFormat) }
    internal val calendar by lazy { AndroidCalendarPort(this) }
    internal lateinit var taskForeground: TaskForegroundHost
        private set
    internal val flavorHost by lazy { AppFlavorHost(this, applicationScope) }
    private val modelSettingsGeneration = MutableStateFlow(0L)
    internal val models by lazy {
        ModelProfileStore(database.modelProfileDao()) { modelSettingsGeneration.update { it + 1 } }
    }
    internal val mcp by lazy {
        RemoteMcpRuntime(database.mcpServerDao(), credentials, skills, McpResultCards(artifacts), applicationScope)
    }
    internal val skills by lazy {
        AppSkillRuntime().also { registry ->
            registry.installWorkspace(workspaces, artifacts)
            registry.installOffice(artifacts)
            registry.installDevice(this)
            registry.installMemory(memoryBlocks, artifacts)
            registry.installVisionOcr(artifacts)
            flavorHost.installSkills(registry)
        }
    }
    internal val conversations by lazy {
        ConversationRuntime(temporary = false, persistentStore = persistentSessions, localTools = skills,
            foreground = taskForeground, workspaceRoot = workspaces::root,
            workspaceSession = { turn, root, current -> workspaces.access(turn, setOf(root.workspaceId), root, current) },
            workspaceAuthorization = workspaceAuthorization, readMemory = memoryBlocks::enabled,
            verifyWorkspaceSource = workspaces::verifiesSource,
            describeWorkspaceFile = workspaces::describeFile,
            onVisibleTurnRegistered = { page, turn, profile -> flavorHost.bindVisibleTurn(page, turn, profile) },
            ownsInteractiveTurn = flavorHost::ownsInteractiveTurn,
            onConversationRemoved = flavorHost::abandonConversation,
        ).also { runtime ->
            runtime.followModels(models.profiles.combine(modelSettingsGeneration) { rows, _ ->
                rows.mapNotNull { row ->
                    row.toConnection(credentials, models::isCurrent)?.takeIf { hasModelKey(it) }?.let {
                        ConfiguredConversationModel(row.title, row.selected, it)
                    }
                }
            }.catch { emit(emptyList()) })
        }
    }

    @Volatile
    internal var foregroundActivity: MainActivity? = null

    @Volatile
    internal var foregroundTemporaryActivity: TemporaryChatActivity? = null

    internal fun privateConversation(): ConversationRuntime {
        val profiles = ReadOnlyModelProfiles(this)
        return ConversationRuntime(temporary = true, foreground = taskForeground).also { runtime ->
            runtime.followModels(modelSettingsGeneration.map {
                profiles.enabled().mapNotNull { row ->
                    row.toConnection(credentials) { profile ->
                        val current = profiles.findEnabled(profile.profileId)
                        current != null && current.capabilities()?.profile == profile &&
                            (ModelDestinationPolicy().allowsOfficial(profile) || current.hasTemporaryApproval(profile))
                    }?.takeIf { hasModelKey(it) }?.let { ConfiguredConversationModel(row.title, row.selected, it) }
                }
            }.catch { emit(emptyList()) })
        }
    }

    private suspend fun hasModelKey(connection: ConversationModelConnection): Boolean =
        credentials.status(CredentialBinding.forModel(connection.capabilities.profile)) is CredentialStatus.Available

    internal suspend fun writeCuaAudit(scope: SessionScope.Persistent, record: CuaAuditEntity): Boolean {
        if (scope.turn.turnId != record.turnId || !database.ownsPersistentTurn(scope)) return false
        val dao = database.cuaAuditDao()
        return dao.put(record) != -1L || dao.byId(record.snapshotId) == record
    }

    internal suspend fun cuaAudit(snapshotId: String): CuaAuditEntity? = database.cuaAuditDao().byId(snapshotId)
}
