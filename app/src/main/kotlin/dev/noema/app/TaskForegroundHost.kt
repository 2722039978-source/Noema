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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.util.UUID

internal class TaskServiceLease(val owner: SessionScope?) {
    val id = UUID.randomUUID().toString()
    var admitted = false
}

/** All lifecycle and notification commands enter on the main thread. */
internal class TaskForegroundHost(
    private val app: NoemaApplication,
    private val scope: CoroutineScope,
    private val ownsInteractiveTurn: (SessionScope.Persistent) -> Boolean = { false },
    private val startService: (Activity, String) -> Boolean = { activity, lease ->
        UserTaskForegroundService.startFromVisible(activity, lease)
    },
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
        var foreground: TaskServiceLease? = null
        var waitingNotice = false
    }

    private data class UserOperation(val lease: TaskServiceLease, val job: Job)

    private data class QueuedInput(
        val conversationId: String, val model: ModelProfile, val runtime: ConversationRuntime, val text: String,
    )

    private val tasks = linkedMapOf<String, Task>()
    private val started = linkedSetOf<Activity>()
    private val resumed = linkedSetOf<Activity>()
    private val queued = linkedMapOf<String, QueuedInput>()
    private val mutableNotice = MutableStateFlow<TaskForegroundNotice?>(null)
    val notice = mutableNotice.asStateFlow()
    private val mutableRunningLease = MutableStateFlow<TaskServiceLease?>(null)
    val runningLease = mutableRunningLease.asStateFlow()
    private var operation: UserOperation? = null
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
        if (task.foreground != null && mutableNotice.value?.leaseId == task.foreground?.id) {
            mutableNotice.value = task.notice(stage)
        } else if (task.canStartService && mutableNotice.value == null && task.run.isActive) {
            val activity = visibleOwner(task.temporary)
            if (activity != null) {
                task.canStartService = false
                val lease = TaskServiceLease(task.owner)
                task.foreground = lease
                task.reply?.refresh(UUID.randomUUID().toString())
                mutableNotice.value = task.notice(stage)
                if (!startService(activity, lease.id)) serviceLost(lease.id)
            }
        }
        pauseIfUnhosted(task)
    }

    /** The caller has just received a local confirmation from the Activity's focused dialog. */
    fun startConfirmedOperation(job: Job, stage: TaskNoticeStage): TaskServiceLease? {
        if (notice.value != null || !job.isActive) return null
        val activity = visibleOwner(false) ?: return null
        val lease = TaskServiceLease(owner = null)
        operation = UserOperation(lease, job)
        mutableNotice.value = TaskForegroundNotice(lease.id, epoch = -1, temporary = false, stage = stage)
        if (!UserTaskForegroundService.startFromVisible(activity, lease.id, requireActivityFocus = false)) {
            finishOperation(lease)
            return null
        }
        return lease
    }

    fun finishOperation(lease: TaskServiceLease) {
        if (operation?.lease !== lease) return
        operation = null
        retireLease(lease)
    }

    fun admitService(leaseId: String): Boolean {
        val lease = liveLease(leaseId) ?: return false
        if (lease.admitted) return false
        lease.admitted = true
        return true
    }

    fun serviceReady(leaseId: String): Boolean {
        val lease = liveLease(leaseId) ?: return false
        if (!lease.admitted) return false
        mutableRunningLease.value = lease
        return true
    }

    fun serviceLost(leaseId: String) {
        operation?.takeIf { it.lease.id == leaseId }?.let { current ->
            finishOperation(current.lease)
            if (!hasVisibleOwner(false)) current.job.cancel(CancellationException("Foreground service lost"))
            return
        }
        val task = taskForLease(leaseId) ?: return
        retireForeground(task)
        pauseIfUnhosted(task)
    }

    fun stopFromNotification(leaseId: String) {
        if (notice.value?.leaseId != leaseId) return
        operation?.takeIf { it.lease.id == leaseId }?.let { current ->
            current.job.cancel(CancellationException("User stopped the operation"))
            finishOperation(current.lease)
            return
        }
        val task = taskForLease(leaseId) ?: return
        task.run.stop(CancelReason.User)
        retireForeground(task)
    }

    fun openFromNotification(leaseId: String) {
        val task = tasks.values.firstOrNull {
            !it.temporary && ((it.id == leaseId && it.waitingNotice) ||
                (it.foreground?.id == leaseId && notice.value?.leaseId == leaseId))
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
            it.hasService() && it.run.isActive && it.run.epoch == epoch && !it.waitingNotice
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
        val lease = task.foreground ?: return
        task.foreground = null
        retireLease(lease)
    }

    private fun retireLease(lease: TaskServiceLease) {
        mutableRunningLease.compareAndSet(lease, null)
        if (notice.value?.leaseId == lease.id) mutableNotice.value = null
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
        checkNotNull(foreground).id, run.epoch, temporary, stage, replyNonce = reply?.nonce,
    )

    private fun Task.hasService() = foreground?.let { runningLease.value === it } == true

    private fun liveLease(id: String): TaskServiceLease? {
        if (notice.value?.leaseId != id) return null
        return operation?.takeIf { it.lease.id == id && it.job.isActive }?.lease
            ?: taskForLease(id)?.takeIf { it.run.isActive }?.foreground
    }

    private fun taskForLease(id: String) = tasks.values.firstOrNull { it.foreground?.id == id }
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
        if (task.hasService() || hasVisibleOwner(task.temporary) || task.run.status.value.state.noticeStage() == null) return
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
