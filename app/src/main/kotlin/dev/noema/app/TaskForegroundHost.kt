package dev.noema.app

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import dev.noema.agent.AgentTurnState
import dev.noema.agent.CancelReason
import dev.noema.agent.ModelProfile
import dev.noema.agent.RunCoordinator
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.util.UUID

/** All lifecycle and notification commands enter on the main thread. */
internal class TaskForegroundHost(
    private val app: NoemaApplication,
    private val scope: CoroutineScope,
    private val ownsInteractiveTurn: (SessionScope.Persistent) -> Boolean = { false },
    private val startService: (Activity, String) -> Boolean = UserTaskForegroundService.Companion::startFromVisible,
) : Application.ActivityLifecycleCallbacks {
    private class Task(
        val owner: SessionScope,
        val run: RunCoordinator<*>,
        val runtime: ConversationRuntime,
        val model: ModelProfile,
        var canStartService: Boolean,
    ) {
        val id = UUID.randomUUID().toString()
        val temporary = owner is SessionScope.Ephemeral
        val reply = if (temporary) null else NotificationInput(run.epoch, UUID.randomUUID().toString())
        var foregroundId: String? = null
        var serviceRequested = false
        var serviceAdmitted = false
        var serviceRunning = false
        var waitingNotice = false
    }

    private data class QueuedInput(
        val conversationId: String, val model: ModelProfile, val runtime: ConversationRuntime, val text: String,
    )

    private val tasks = linkedMapOf<String, Task>()
    private val started = linkedSetOf<Activity>()
    private val resumed = linkedSetOf<Activity>()
    private val queued = linkedMapOf<String, QueuedInput>()
    private val mutableNotice = MutableStateFlow<TaskForegroundNotice?>(null)
    val notice = mutableNotice.asStateFlow()
    private val mutableOpenRequest = MutableStateFlow<String?>(null)
    val openRequests = mutableOpenRequest.asStateFlow()

    init { app.registerActivityLifecycleCallbacks(this) }

    fun track(owner: SessionScope, run: RunCoordinator<*>, runtime: ConversationRuntime, model: ModelProfile, fromVisibleInput: Boolean) {
        val task = Task(owner, run, runtime, model, fromVisibleInput)
        tasks[task.id] = task
        scope.launch {
            run.status.takeWhile { status ->
                if (tasks[task.id] !== task) return@takeWhile false
                applyState(task, status.state)
                !status.state.taskSettled()
            }.collect { }
        }
    }

    private fun applyState(task: Task, state: AgentTurnState) {
        val stage = state.noticeStage()
        if (stage == null) {
            retireForeground(task)
            if (state is AgentTurnState.AwaitingApproval && !task.temporary && !task.waitingNotice) {
                task.waitingNotice = true
                UserTaskForegroundService.showApprovalNotice(app, task.id)
            } else if (state !is AgentTurnState.AwaitingApproval) clearWaiting(task)
            if (state.taskSettled()) {
                if (state is AgentTurnState.Delivered) {
                    val text = task.reply?.takeQueued()
                    if (text != null && queued.size < 8) {
                        val id = task.owner.turn.conversationId
                        queued[id] = QueuedInput(id, task.model, task.runtime, text)
                    }
                }
                tasks.remove(task.id)
                deliverReadyInputs()
            }
            return
        }

        clearWaiting(task)
        if (task.foregroundId != null && mutableNotice.value?.leaseId == task.foregroundId) {
            mutableNotice.value = task.notice(stage)
        } else if (task.canStartService && mutableNotice.value == null && task.run.isActive) {
            val activity = visibleOwner(task.temporary)
            if (activity != null) {
                task.canStartService = false
                task.serviceRequested = true
                val leaseId = UUID.randomUUID().toString()
                task.foregroundId = leaseId
                task.reply?.refresh(UUID.randomUUID().toString())
                mutableNotice.value = task.notice(stage)
                if (!startService(activity, leaseId)) serviceLost(leaseId)
            }
        }
        pauseIfUnhosted(task)
    }

    fun admitService(leaseId: String): Boolean {
        val task = taskForLease(leaseId) ?: return false
        if (notice.value?.leaseId != leaseId || !task.serviceRequested || task.serviceAdmitted || !task.run.isActive) return false
        task.serviceAdmitted = true
        return true
    }

    fun serviceReady(leaseId: String): Boolean {
        val task = taskForLease(leaseId) ?: return false
        if (notice.value?.leaseId != leaseId || !task.serviceAdmitted || !task.run.isActive) return false
        task.serviceRunning = true
        return true
    }

    fun serviceLost(leaseId: String) {
        val task = taskForLease(leaseId) ?: return
        if (!task.serviceRequested && !task.serviceRunning) return
        retireForeground(task)
        pauseIfUnhosted(task)
    }

    fun stopFromNotification(leaseId: String) {
        val task = taskForLease(leaseId)?.takeIf { notice.value?.leaseId == leaseId } ?: return
        task.run.stop(CancelReason.User)
        retireForeground(task)
    }

    fun openFromNotification(leaseId: String) {
        val task = tasks.values.firstOrNull {
            !it.temporary && ((it.id == leaseId && it.waitingNotice) ||
                (it.foregroundId == leaseId && notice.value?.leaseId == leaseId))
        } ?: return
        mutableOpenRequest.value = task.owner.turn.conversationId
    }

    fun consumeOpenRequest(conversationId: String) { mutableOpenRequest.compareAndSet(conversationId, null) }

    fun forgetConversation(conversationId: String) {
        queued.remove(conversationId)
        consumeOpenRequest(conversationId)
        tasks.values.filter { !it.temporary && it.owner.turn.conversationId == conversationId }.forEach { task ->
            tasks.remove(task.id)
            clearWaiting(task)
            retireForeground(task)
        }
    }

    fun enqueueNotificationReply(leaseId: String, epoch: Long, nonce: String, text: String): Boolean {
        val task = taskForLease(leaseId)?.takeIf { notice.value?.leaseId == leaseId && !it.temporary &&
            it.serviceRunning && it.run.isActive && it.run.epoch == epoch && !it.waitingNotice
        } ?: return false
        if (app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false ||
            task.run.status.value.state.noticeStage() == null || task.reply?.accept(epoch, nonce, text) != true
        ) return false
        val stage = task.run.status.value.state.noticeStage() ?: return false
        mutableNotice.value = task.notice(stage)
        return true
    }

    fun trustedConfirmationHandled(run: RunCoordinator<*>) {
        val task = tasks.values.firstOrNull { it.run === run } ?: return
        if (visibleOwner(task.temporary) != null && task.run.isActive) {
            task.canStartService = true
            val current = task.run.status.value.state
            if (current.noticeStage() != null) applyState(task, current)
        }
    }

    fun transcriptSettled() { deliverReadyInputs() }

    private fun clearWaiting(task: Task) {
        if (!task.waitingNotice) return
        task.waitingNotice = false
        UserTaskForegroundService.clearApprovalNotice(app, task.id)
    }

    private fun retireForeground(task: Task) {
        if (notice.value?.leaseId == task.foregroundId) mutableNotice.value = null
        task.foregroundId = null
        task.serviceRequested = false
        task.serviceAdmitted = false
        task.serviceRunning = false
    }

    private fun deliverReadyInputs() {
        if (visibleOwner(false) == null || app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return
        val drained = queued.values.filter { input ->
            val conversation = input.runtime.state.value.conversation(input.conversationId)
            conversation != null && !conversation.busy
        }
        drained.forEach { input ->
            queued.remove(input.conversationId)
            if (input.runtime.state.value.model?.profile == input.model) {
                scope.launch { input.runtime.submitNotificationInput(input.conversationId, input.text, input.model) }
            }
        }
    }

    private fun Task.notice(stage: TaskNoticeStage) = TaskForegroundNotice(
        checkNotNull(foregroundId), run.epoch, temporary, stage, replyNonce = reply?.nonce,
    )

    private fun taskForLease(id: String) = tasks.values.firstOrNull { it.foregroundId == id }
    private fun visibleOwner(temporary: Boolean): Activity? =
        findOwner(temporary, resumed, Lifecycle.State.RESUMED)

    private fun hasVisibleOwner(temporary: Boolean): Boolean =
        findOwner(temporary, started, Lifecycle.State.STARTED) != null

    private fun findOwner(temporary: Boolean, observed: Set<Activity>, minimumState: Lifecycle.State): Activity? {
        val live = if (temporary) app.foregroundTemporaryActivity else app.foregroundActivity
        return resolveTaskOwner(observed.lastOrNull { it.matches(temporary) }, live, minimumState) { activity ->
            (activity as? ComponentActivity)?.takeUnless { it.isDestroyed }?.lifecycle?.currentState
        }
    }

    private fun pauseIfUnhosted(task: Task) {
        if (task.serviceRunning || hasVisibleOwner(task.temporary) || task.run.status.value.state.noticeStage() == null) return
        if ((task.owner as? SessionScope.Persistent)?.let(ownsInteractiveTurn) == true) return
        task.run.pauseForBackground()
    }

    private fun Activity.matches(temporary: Boolean) =
        if (temporary) this is TemporaryChatActivity else this is MainActivity

    override fun onActivityStarted(activity: Activity) { started.add(activity) }
    override fun onActivityResumed(activity: Activity) {
        resumed.add(activity)
        deliverReadyInputs()
    }
    override fun onActivityPaused(activity: Activity) { resumed.remove(activity) }
    override fun onActivityStopped(activity: Activity) {
        started.remove(activity)
        tasks.values.toList().forEach(::pauseIfUnhosted)
    }
    override fun onActivityDestroyed(activity: Activity) { resumed.remove(activity); started.remove(activity) }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}

internal fun <Owner> resolveTaskOwner(
    fromCallbacks: Owner?,
    live: Owner?,
    minimumState: Lifecycle.State,
    lifecycleState: (Owner) -> Lifecycle.State?,
): Owner? = fromCallbacks ?: live?.takeIf { lifecycleState(it)?.isAtLeast(minimumState) == true }

private fun AgentTurnState.noticeStage(): TaskNoticeStage? = when (this) {
    AgentTurnState.Input -> TaskNoticeStage.Preparing
    is AgentTurnState.Reasoning -> TaskNoticeStage.Reasoning
    is AgentTurnState.Tooling -> TaskNoticeStage.Tooling
    is AgentTurnState.Executing -> TaskNoticeStage.Executing
    else -> null
}

private fun AgentTurnState.taskSettled() = when (this) {
    is AgentTurnState.Delivered, is AgentTurnState.Failed, is AgentTurnState.Cancelled, is AgentTurnState.Paused -> true
    else -> false
}

/** An in-memory reply slot for a single ordinary running turn. */
internal class NotificationInput(private val epoch: Long, nonce: String) {
    var nonce: String? = nonce
        private set
    private var queued: String? = null

    fun accept(epoch: Long, nonce: String, text: String): Boolean {
        if (epoch != this.epoch || nonce != this.nonce) return false
        val input = taskReplyText(text) ?: return false
        this.nonce = null
        queued = input
        return true
    }

    fun takeQueued(): String? = queued.also { queued = null }

    fun refresh(nonce: String) {
        this.nonce = nonce.takeIf { queued == null }
    }
}
