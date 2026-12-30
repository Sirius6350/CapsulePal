package com.capsulepal.app

import android.content.Context
import android.os.PowerManager
import com.capsulepal.app.data.db.CapsuleDatabase
import com.capsulepal.app.data.backup.BackupKind
import com.capsulepal.app.data.backup.BackupRepository
import com.capsulepal.app.data.model.AlarmPoint
import com.capsulepal.app.data.model.AppSettings
import com.capsulepal.app.data.model.PartnerProfile
import com.capsulepal.app.data.model.Task
import com.capsulepal.app.data.model.TaskDraft
import com.capsulepal.app.data.model.TaskStatus
import com.capsulepal.app.data.model.TemplateType
import com.capsulepal.app.data.repo.BatteryRepository
import com.capsulepal.app.data.repo.GeekRepository
import com.capsulepal.app.data.repo.InstantTodoRepository
import com.capsulepal.app.data.repo.PartnerRepository
import com.capsulepal.app.data.repo.PlanRepository
import com.capsulepal.app.data.repo.SettingsRepository
import com.capsulepal.app.data.repo.TaskRepository
import com.capsulepal.app.data.model.ReminderRule
import com.capsulepal.app.data.model.ReminderActionType
import com.capsulepal.app.data.model.ReminderTriggerType
import com.capsulepal.app.data.model.needsBackgroundWatch
import com.capsulepal.app.data.model.toReminderTriggerType
import com.capsulepal.app.domain.GrowthRules
import com.capsulepal.app.domain.ReminderDiagnostics
import com.capsulepal.app.domain.ReminderPolicy
import com.capsulepal.app.domain.ReminderTrace
import com.capsulepal.app.domain.SignalType
import com.capsulepal.app.domain.SystemSignal
import com.capsulepal.app.domain.TaskStepSchedule
import com.capsulepal.app.domain.TimeUtils
import com.capsulepal.app.domain.TriggerEngine
import com.capsulepal.app.domain.TriggerSuggestion
import com.capsulepal.app.monitor.BatteryMonitor
import com.capsulepal.app.monitor.RuntimeMetrics
import com.capsulepal.app.notifier.InstantTodoNotifier
import com.capsulepal.app.notifier.NotificationActions
import com.capsulepal.app.notifier.NotificationPlan
import com.capsulepal.app.notifier.NotificationValidator
import com.capsulepal.app.notifier.TaskNotificationCoordinator
import com.capsulepal.app.scheduler.AlarmScheduler
import com.capsulepal.app.service.FloatingKeepAliveService
import com.capsulepal.app.service.LiveUpdateService
import com.capsulepal.app.service.MetricOverlayController
import com.capsulepal.app.service.OverlayDotController
import com.capsulepal.app.signals.SystemSignalProvider
import com.capsulepal.app.signals.UsageAccess
import com.capsulepal.app.signals.WifiSsidReader
import com.capsulepal.app.widget.CapsuleWidgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

data class CompletionOutcome(
    val taskTitle: String,
    val gainedXp: Int,
    val profile: PartnerProfile,
    val fullXpRemaining: Int
)

enum class RestoreResult {
    /** 已按当前时间回溯到准备前 / 准备中 / 进行中。 */
    RESTORED,

    /** 待办时间已经结束，无法恢复。 */
    ENDED,

    /** 当前状态本来就是空的，无需恢复。 */
    NOT_RESTORABLE
}

class AppContainer(context: Context) {

    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val database = CapsuleDatabase.get(appContext)

    /**
     * 桌面组件的数据不经过 ViewModel，这里用 Room 的失效通知统一驱动：
     * 待办的任何写入（新建、完成、撤销、删除、通知栏操作、跨天结算）都会立刻推一次组件，
     * 且绕过节流，解决「组件不跟着 app 更新」的根因。
     */
    init {
        appScope.launch {
            database.invalidationTracker.createFlow("tasks").collect {
                CapsuleWidgets.requestUpdate(appContext, 0L, force = true)
            }
        }
    }

    val taskRepository = TaskRepository(
        database.taskDao(),
        database.templateDao(),
        database.groupDao(),
        database.planDao()
    )
    val planRepository = PlanRepository(
        database.planDao(),
        database.taskDao()
    )
    val settingsRepository = SettingsRepository(appContext)
    val partnerRepository = PartnerRepository(appContext)
    val batteryRepository = BatteryRepository(database.batteryDao())
    val geekRepository = GeekRepository(appContext, database.batteryDao())
    val batteryMonitor = BatteryMonitor(
        appContext,
        batteryRepository,
        geekRepository,
        settingsRepository,
        appScope
    )
    val scheduler = AlarmScheduler(appContext)
    val notifications = TaskNotificationCoordinator(
        appContext,
        taskRepository,
        planRepository,
        settingsRepository,
        chargingState = { batteryMonitor.state.value }
    )
    val signals = SystemSignalProvider(appContext, appScope)

    /** 悬浮点窗口管理器：挂在 Application 上，服务重建也不丢窗口。 */
    val overlayDot = OverlayDotController(appContext)

    /** 极客版独立指标悬浮窗：与保活悬浮点互不影响。可拖动、双击关闭。 */
    val metricOverlay = MetricOverlayController(
        appContext,
        onRequestClose = {
            appScope.launch { settingsRepository.setMetricOverlayEnabled(false) }
        },
        onPositionChanged = { x, y ->
            appScope.launch { settingsRepository.setMetricOverlayPosition(x, y) }
        }
    )

    /** 即时待办只活在进程内存里，杀进程即消失。 */
    val instantTodoRepository = InstantTodoRepository()
    val instantTodoNotifier = InstantTodoNotifier(appContext)

    val backupRepository = BackupRepository(
        context = appContext,
        taskRepository = taskRepository,
        planRepository = planRepository,
        partnerRepository = partnerRepository,
        settingsRepository = settingsRepository,
        batteryDao = database.batteryDao(),
        batteryRepository = batteryRepository,
        geekRepository = geekRepository
    ) { onBackupRestored() }

    private val triggerEngine = TriggerEngine()
    private val _triggerSuggestion = MutableStateFlow<TriggerSuggestion?>(null)
    val triggerSuggestion: StateFlow<TriggerSuggestion?> = _triggerSuggestion

    /** 充电时进程内的 1 秒刷新兜底，服务拉不起来时也能实时更新功率。 */
    private var chargingTickerJob: Job? = null

    /** 进程存活时按“时间边界”精确刷新上岛，不依赖系统闹钟是否准时。 */
    private var boundaryTickerJob: Job? = null

    /** 边界临近时临时持有，保证协程定时不会被 Doze 挂起。 */
    private var boundaryWakeLock: PowerManager.WakeLock? = null

    private val _exactAlarmAvailable = MutableStateFlow(true)
    val exactAlarmAvailable: StateFlow<Boolean> = _exactAlarmAvailable

    fun start() {
        _exactAlarmAvailable.value = scheduler.canScheduleExact()
        appScope.launch {
            notifications.cancelPreview()
            // 新进程里内存态一定是空的：清掉上次进程遗留的即时待办通知。
            instantTodoNotifier.cancel()
            taskRepository.seedTemplatesIfEmpty()
            val settings = settingsRepository.settings.first()
            // 旧版本编辑重复待办会把 seriesId 写成 0：启动时先把系列关系修回来，再补未来实例。
            taskRepository.repairSeriesLinks()
            taskRepository.ensureSeriesHorizon(include = { settings.version.isTaskVisible(it) })
            partnerRepository.ensureCompanionSince()
            syncRuntimeMetrics(settings)
            syncBackgroundWatch(settings)
            sweepFinishedTasks(refresh = false)
            val open = taskRepository.openTasks().filter { settings.version.isTaskVisible(it) }
            scheduler.reschedule(open)
            startBoundaryTicker()
            refreshCalendarNow()
            rescheduleCalendarWatch()
            LiveUpdateService.refresh(appContext)
        }
        signals.start()
        batteryMonitor.start()
        observeChargingForIsland()
        observeSignals()
    }

    /** 插拔电源时立刻刷新上岛，不必等下一次 60 秒轮询。 */
    private fun observeChargingForIsland() {
        appScope.launch {
            var lastPlugged: Boolean? = null
            batteryMonitor.state.collect { state ->
                // 到充电上限后系统会暂停充电但仍插着电，这里按“是否插电”判断。
                val plugged = state?.let { it.reading.charging || it.reading.plugged } == true
                // 电池读数同时驱动桌面组件的电量/温度；内部已做 20 秒节流。
                CapsuleWidgets.requestUpdate(appContext)
                if (plugged != lastPlugged) {
                    lastPlugged = plugged
                    LiveUpdateService.refresh(appContext)
                    if (plugged) startChargingTicker() else stopChargingTicker()
                }
            }
        }
    }

    /**
     * 插电后立刻开始每秒刷新一次。
     * 正常情况下由 LiveUpdateService 的刷新循环负责；当后台拉不起前台服务时
     * （例如待办点过“收到”后服务已停止），这里直接投递通知兜底，
     * 保证充电功率从第一秒起就是实时的，而不是等一分钟后的下一轮刷新。
     */
    private fun startChargingTicker() {
        chargingTickerJob?.cancel()
        chargingTickerJob = appScope.launch {
            while (true) {
                delay(1_000L)
                val plugged = batteryMonitor.state.value
                    ?.let { it.reading.charging || it.reading.plugged } == true
                if (!plugged) break
                if (!LiveUpdateService.isRunning()) refreshIslandDirect()
            }
        }
    }

    private fun stopChargingTicker() {
        chargingTickerJob?.cancel()
        chargingTickerJob = null
    }

    /**
     * 时间边界定时器：进程活着时，到下一个“准备 / 开始 / 结束”时刻立刻刷新一次上岛。
     * 岛本身是时间驱动的，只要被触发就会显示；这样即使系统闹钟晚到或不触发，
     * 只要进程还在（后台保活 / 悬浮点常驻），上岛也能准点。
     * 边界很远时只睡不刷新，避免无谓拉起前台服务；Doze 下协程不跑，几乎不耗电。
     */
    private fun startBoundaryTicker() {
        boundaryTickerJob?.cancel()
        boundaryTickerJob = appScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val next = nextBoundaryAtMillis()
                val remaining = next?.let { it - now }
                if (remaining != null && remaining <= CRITICAL_BOUNDARY_MILLIS) {
                    // 边界进入临界窗口：主动持锁把 CPU 撑到边界。
                    // 系统把闹钟批量延后 1~3 分钟时，进程内的定时刷新仍能准点发出。
                    acquireBoundaryWakeLock(remaining + BOUNDARY_WAKE_LOCK_EXTRA_MILLIS)
                    try {
                        delay(remaining.coerceAtLeast(0L))
                        runCatching { LiveUpdateService.refresh(appContext) }
                    } finally {
                        releaseBoundaryWakeLock()
                    }
                } else {
                    // 离边界还远：分段睡，进入临界窗口后再持锁，避免长时间耗电。
                    val untilCritical = if (remaining == null) {
                        BOUNDARY_IDLE_MILLIS
                    } else {
                        remaining - CRITICAL_BOUNDARY_MILLIS
                    }
                    delay(untilCritical.coerceIn(1_000L, BOUNDARY_IDLE_MILLIS))
                }
            }
        }
    }

    private fun acquireBoundaryWakeLock(timeoutMillis: Long) {
        runCatching {
            releaseBoundaryWakeLock()
            val manager = appContext.getSystemService(PowerManager::class.java) ?: return
            boundaryWakeLock = manager
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CapsulePal:boundary")
                .apply {
                    setReferenceCounted(false)
                    acquire(timeoutMillis.coerceIn(1_000L, BOUNDARY_WAKE_LOCK_MAX_MILLIS))
                }
        }
    }

    private fun releaseBoundaryWakeLock() {
        runCatching { boundaryWakeLock?.let { if (it.isHeld) it.release() } }
        boundaryWakeLock = null
    }

    private suspend fun nextBoundaryAtMillis(): Long? {
        val now = System.currentTimeMillis()
        val version = settingsRepository.settings.first().version
        return taskRepository.openTasks()
            .filter { version.isTaskVisible(it) }
            .asSequence()
            .flatMap { sequenceOf(it.prepareStartMillis, it.startMillis, it.endMillis) }
            .filter { it > now }
            .minOrNull()
    }

    /** 创建即时待办：只写内存；已有未完成时返回 false。 */
    fun createInstantTodo(title: String): Boolean {
        val created = instantTodoRepository.create(title)
        if (created) {
            instantTodoRepository.current()?.let(instantTodoNotifier::post)
            CapsuleWidgets.requestUpdate(appContext, 0L)
            LiveUpdateService.refresh(appContext)
        }
        return created
    }

    /** 完成即时待办：立刻从页面与通知里消失，不写任何数据库。 */
    fun completeInstantTodo() {
        if (instantTodoRepository.complete() != null) {
            instantTodoNotifier.cancel()
            CapsuleWidgets.requestUpdate(appContext, 0L)
            LiveUpdateService.refresh(appContext)
        }
    }

    /** 普通待办通知刷新后，最后再投递即时待办，尽量让它占据岛上主位。 */
    internal fun refreshInstantTodoNotification() {
        instantTodoRepository.current()?.let(instantTodoNotifier::post)
    }

    /**
     * 后台启动前台服务被系统拦截时的兜底：直接投递一次当前上岛通知，
     * 至少让充电岛 / 任务岛出现，而不是完全静默。
     */
    internal fun refreshIslandDirect() {
        appScope.launch {
            when (val plan = notifications.buildPlan()) {
                is NotificationPlan.Live -> notifications.postLive(
                    plan.notification,
                    NotificationActions.islandNotificationId(plan.content)
                )
                is NotificationPlan.Fallback -> notifications.postFallback(
                    plan.notification,
                    NotificationActions.islandNotificationId(plan.content)
                )
                NotificationPlan.None -> notifications.cancel()
            }
            refreshInstantTodoNotification()
        }
    }

    fun onForeground(foreground: Boolean) {
        if (foreground) {
            batteryMonitor.poke()
            CapsuleWidgets.requestUpdate(appContext, 5_000L)
            // 进程在后台被系统回收时前台服务可能没起来（后台不允许启动），
            // 回到前台立刻补一次，避免 WiFi / 应用启动这类纯进程内监听失效。
            syncBackgroundWatch()
            // 不再等系统回调或下一轮轮询：直接对一次当前 WiFi 状态。
            signals.checkWifiNow()
            appScope.launch {
                sweepFinishedTasks()
                refreshCalendarNow()
                // 进程可能长期保活，跨天后闹钟不会自动升级；回到前台补一次重排。
                rescheduleVisibleTasks()
            }
            // 回到前台时补一次上岛刷新：充电岛被系统收掉后能在这里恢复。
            LiveUpdateService.refresh(appContext)
        }
    }

    /** 版本切换后即时生效：重排闹钟与上岛、同步后台服务，并让电池轮询按新版本工作。 */
    fun onVersionChanged() {
        CapsuleWidgets.requestUpdate(appContext, 0L)
        appScope.launch {
            val settings = settingsRepository.settings.first()
            syncRuntimeMetrics(settings)
            val open = taskRepository.openTasks()
            val visible = open.filter { settings.version.isTaskVisible(it) }
            val hidden = open.filterNot { settings.version.isTaskVisible(it) }
            // 切到隐藏模块时撤销闹钟、提醒与任务岛，数据本身保留。
            hidden.forEach { task ->
                scheduler.cancelTask(task.id)
                notifications.cancelReminder(task.id)
            }
            scheduler.reschedule(visible)
            if (hidden.isNotEmpty()) {
                notifications.cancel()
            }
            if (settings.version.showReminders) {
                rescheduleCalendarWatch()
            } else {
                // 极简效率 / 极简待办不提供提醒：切过来就撤掉日历心跳与进行中的提醒。
                scheduler.cancelCalendarWatch()
                notifications.cancelReminder()
            }
            syncBackgroundWatch(settings)
            batteryMonitor.poke()
            LiveUpdateService.refresh(appContext)
        }
    }

    /** 只给当前版本可见的模块排闹钟；隐藏模块的待办保持冻结。 */
    private suspend fun rescheduleVisibleTasks() {
        val version = settingsRepository.settings.first().version
        scheduler.reschedule(taskRepository.openTasks().filter { version.isTaskVisible(it) })
    }

    suspend fun completeTask(task: Task, refresh: Boolean = true): CompletionOutcome? {
        val current = taskRepository.task(task.id) ?: return null
        if (current.status == TaskStatus.COMPLETED) return null
        if (!current.isOpen && current.status != TaskStatus.SKIPPED) return null

        val settings = settingsRepository.settings.first()
        var profile = partnerRepository.profile.first()
        var gainedXp = 0
        val previousAward = taskRepository.awardedXp(current.id)
        val awardedXp: Int
        if (previousAward > 0) {
            // 改回完成或从空状态重新完成：补回该任务上次所得，避免反复切换刷分。
            awardedXp = previousAward
            gainedXp = awardedXp
            profile = partnerRepository.addCompletion(awardedXp)
        } else {
            gainedXp = GrowthRules.xpForCompletion(profile.completedToday, settings.dailyFullXpCount)
            profile = partnerRepository.addCompletion(gainedXp)
            awardedXp = gainedXp
        }
        taskRepository.setStatusWithXp(current.id, TaskStatus.COMPLETED, awardedXp)
        scheduler.cancelTask(current.id)
        notifications.cancelReminder(current.id)
        if (refresh) LiveUpdateService.refresh(appContext)
        return CompletionOutcome(
            taskTitle = current.title,
            gainedXp = gainedXp,
            profile = profile,
            fullXpRemaining = GrowthRules.fullXpRemaining(
                profile.completedToday,
                settings.dailyFullXpCount
            )
        )
    }

    /** 已完成 → 未完成：回扣该任务所得经验（等级允许下降）。 */
    suspend fun uncompleteTask(task: Task): Int? {
        val current = taskRepository.task(task.id) ?: return null
        if (current.status != TaskStatus.COMPLETED) return null
        val refund = taskRepository.awardedXp(current.id)
        // 保留 awardedXp，用户改回完成时可原额补回。
        taskRepository.setStatusWithXp(current.id, TaskStatus.SKIPPED, refund)
        if (refund > 0) {
            partnerRepository.removeCompletion(refund)
        }
        scheduler.cancelTask(current.id)
        LiveUpdateService.refresh(appContext)
        return refund
    }

    /**
     * 完成 / 未完成 → 空：回扣该任务所得成长，并按当前时间回溯到准备前、准备中或进行中。
     * 已结束的待办不再允许恢复。
     */
    suspend fun restoreTask(task: Task): RestoreResult {
        val current = taskRepository.task(task.id) ?: return RestoreResult.NOT_RESTORABLE
        if (current.status != TaskStatus.COMPLETED && current.status != TaskStatus.SKIPPED) {
            return RestoreResult.NOT_RESTORABLE
        }
        if (current.permanent) {
            // 常驻待办没有结束时间，随时可以恢复为待完成（同时清零结算日期）。
            if (current.status == TaskStatus.COMPLETED) {
                val refund = taskRepository.awardedXp(current.id)
                if (refund > 0) partnerRepository.removeCompletion(refund)
            }
            taskRepository.setStatus(current.id, TaskStatus.IDLE)
            settingsRepository.clearAcknowledgedTask(current.id)
            notifications.cancelReminder(current.id)
            LiveUpdateService.refresh(appContext)
            return RestoreResult.RESTORED
        }
        val now = System.currentTimeMillis()
        if (current.endMillis <= now) return RestoreResult.ENDED
        if (current.status == TaskStatus.COMPLETED) {
            val refund = taskRepository.awardedXp(current.id)
            // 保留 awardedXp，再次完成时按原额补回。
            if (refund > 0) {
                partnerRepository.removeCompletion(refund)
            }
        }
        val restored = when {
            now >= current.startMillis -> TaskStatus.IN_PROGRESS
            current.prepareMinutes > 0 && now >= current.prepareStartMillis ->
                TaskStatus.PREPARE_WINDOW
            else -> TaskStatus.IDLE
        }
        taskRepository.setStatus(current.id, restored)
        settingsRepository.clearAcknowledgedTask(current.id)
        scheduler.scheduleTask(current.copy(status = restored))
        notifications.cancelReminder(current.id)
        LiveUpdateService.refresh(appContext)
        return RestoreResult.RESTORED
    }

    /** 把今天已经结束但还没处理的待办静默结算为完成。 */
    suspend fun sweepFinishedTasks(refresh: Boolean = true) {
        val now = System.currentTimeMillis()
        val todayStart = TimeUtils.startOfDay(LocalDate.now())
        val version = settingsRepository.settings.first().version
        val finished = taskRepository.openTasks()
            .filter { version.isTaskVisible(it) }
            .filter { it.endMillis in todayStart..now }
            .sortedBy { it.endMillis }
        finished.forEach { completeTask(it, refresh = false) }
        if (refresh) LiveUpdateService.refresh(appContext)
    }

    suspend fun skipTask(task: Task) {
        taskRepository.setStatus(task.id, TaskStatus.SKIPPED)
        scheduler.cancelTask(task.id)
        notifications.cancelReminder(task.id)
        LiveUpdateService.refresh(appContext)
    }

    /**
     * 有步骤的待办点「继续」：把当前步骤提前记为完成并切到下一步。
     * 只记录手动推进的位置，不移动其他步骤的原定时间；最后一步点继续后进入普通倒计时。
     */
    suspend fun advanceTaskStep(taskId: Long): String? {
        val task = taskRepository.task(taskId) ?: return null
        val now = System.currentTimeMillis()
        val label = task.title.ifBlank { "待办" }
        // 允许“提前开始”的待办（状态已是进行中但还没到原定开始时间）继续推进；
        // 只有准备阶段（状态仍是 PREPARE_WINDOW 且未到开始时间）才不允许。
        val started = task.status == TaskStatus.IN_PROGRESS || now >= task.startMillis
        if (!task.isOpen || !started || now >= task.endMillis) {
            ReminderTrace.record(label, "继续失败：当前不在进行中", false)
            return null
        }
        if (task.status != TaskStatus.IN_PROGRESS) {
            taskRepository.setStatus(taskId, TaskStatus.IN_PROGRESS)
        }
        val spans = TaskStepSchedule.spans(task)
        val current = TaskStepSchedule.progress(task, now).current
        if (spans.isEmpty() || current == null) {
            ReminderTrace.record(label, "继续失败：已经到最后一步之后", false)
            return null
        }
        val next = current.index + 1
        val rows = taskRepository.setStepCursor(taskId, next, now)
        // 读完再写一次，确认推进确实落库；顺便暴露 id 不匹配之类的问题。
        val readBack = taskRepository.task(taskId)
        if (rows <= 0 ||
            readBack?.stepCursorIndex != next ||
            readBack?.stepCursorAtMillis != now
        ) {
            ReminderTrace.record(
                label,
                "继续失败：步骤进度未写入（rows=$rows, cursor=${readBack?.stepCursorIndex}）",
                false
            )
            return null
        }
        LiveUpdateService.refresh(appContext)
        val nextTitle = spans.getOrNull(next)?.step?.title
        return if (nextTitle != null) {
            ReminderTrace.record(label, "已进入下一步：$nextTitle", true)
            nextTitle
        } else {
            ReminderTrace.record(label, "所有步骤已完成，进入收尾倒计时", true)
            "收尾倒计时"
        }
    }

    /** 点“收到”：不改任务状态，只让这一项不再上岛。 */
    suspend fun acknowledgeTask(taskId: Long) {
        settingsRepository.setAcknowledgedTask(taskId)
        notifications.onTaskAcknowledged(taskId)
        if (_triggerSuggestion.value?.taskId == taskId) {
            _triggerSuggestion.value = null
        }
        notifications.cancelReminder(taskId)
        notifications.cancel()
    }

    suspend fun startTaskNow(task: Task, phase: com.capsulepal.app.data.model.TaskPhase) {
        val status = if (phase == com.capsulepal.app.data.model.TaskPhase.PREPARE) {
            TaskStatus.PREPARE_WINDOW
        } else {
            TaskStatus.IN_PROGRESS
        }
        taskRepository.setStatus(task.id, status)
        notifications.cancelReminder(task.id)
        LiveUpdateService.refresh(appContext)
    }

    /** 长按待办 → 立即开始：把这一次挪到此刻并进入进行中。 */
    suspend fun startTaskRightNow(task: Task) {
        val now = LocalTime.now().withSecond(0).withNano(0)
        scheduler.cancelTask(task.id)
        notifications.cancelReminder(task.id)
        settingsRepository.clearAcknowledgedTask(task.id)
        if (_triggerSuggestion.value?.taskId == task.id) {
            _triggerSuggestion.value = null
        }
        taskRepository.startAtNow(task.id, LocalDate.now(), now.hour * 60 + now.minute)
        rescheduleVisibleTasks()
        LiveUpdateService.refresh(appContext)
    }

    /** 长按待办 → 挪到以后：只改日期，状态回到待开始。 */
    suspend fun moveTaskTo(task: Task, date: LocalDate) {
        val current = taskRepository.task(task.id) ?: task
        val refund = if (current.status == TaskStatus.COMPLETED) {
            taskRepository.awardedXp(task.id)
        } else {
            0
        }
        scheduler.cancelTask(task.id)
        notifications.cancelReminder(task.id)
        settingsRepository.clearAcknowledgedTask(task.id)
        if (_triggerSuggestion.value?.taskId == task.id) {
            _triggerSuggestion.value = null
        }
        taskRepository.moveToDate(task.id, date)
        if (refund > 0) {
            partnerRepository.removeCompletion(refund)
        }
        rescheduleVisibleTasks()
        LiveUpdateService.refresh(appContext)
    }

    /**
     * 长按待办 → 挪到最近：
     * - 有进行中的待办时排到它结束后，否则从此刻算起；
     * - 向上取整到下一个 5 分钟整点；
     * - 只改这一次，状态回到待开始；已完成的先回扣本次成长值。
     */
    suspend fun moveTaskToNearest(task: Task, activeEndMillis: Long? = null): LocalDateTime {
        val nowMillis = System.currentTimeMillis()
        val baseMillis = activeEndMillis?.takeIf { it > nowMillis } ?: nowMillis
        val base = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(baseMillis),
            java.time.ZoneId.systemDefault()
        )
        var target = base.withSecond(0).withNano(0)
        if (base.second > 0 || base.nano > 0) {
            target = target.plusMinutes(1)
        }
        val remainder = target.minute % 5
        if (remainder != 0) {
            target = target.plusMinutes((5 - remainder).toLong())
        }

        val current = taskRepository.task(task.id) ?: task
        val refund = if (current.status == TaskStatus.COMPLETED) {
            taskRepository.awardedXp(task.id)
        } else {
            0
        }
        scheduler.cancelTask(task.id)
        notifications.cancelReminder(task.id)
        settingsRepository.clearAcknowledgedTask(task.id)
        if (_triggerSuggestion.value?.taskId == task.id) {
            _triggerSuggestion.value = null
        }
        taskRepository.moveToTime(task.id, target.toLocalDate(), target.hour * 60 + target.minute)
        if (refund > 0) {
            partnerRepository.removeCompletion(refund)
        }
        rescheduleVisibleTasks()
        LiveUpdateService.refresh(appContext)
        return target
    }

    suspend fun saveTask(draft: TaskDraft): Long {
        val result = taskRepository.upsertDetailed(draft)
        val id = result.id
        // 编辑重复规则 / 改回仅一次时，系列里被收缩掉的实例要撤掉闹钟与通知。
        result.removedIds.forEach { removed ->
            scheduler.cancelTask(removed)
            notifications.cancelReminder(removed)
        }
        val task = taskRepository.task(id)
        if (task != null) {
            if (task.permanent) {
                // 常驻待办没有时间条件，不排闹钟也不保留旧闹钟。
                scheduler.cancelTask(id)
                notifications.cancelReminder(id)
            } else {
                _exactAlarmAvailable.value = scheduler.scheduleTask(task)
            }
        }
        // 重复任务会展开成多个实例，统一重建一遍开放任务的闹钟；常驻待办不铺系列。
        if (!draft.permanent && draft.repeat != com.capsulepal.app.data.model.RepeatRule.ONCE) {
            rescheduleVisibleTasks()
        }
        // 只有新增（而不是编辑已有待办）才触发自动备份。
        if (draft.id == 0L) autoBackup()
        return id
    }

    suspend fun deleteTask(taskId: Long) {
        scheduler.cancelTask(taskId)
        notifications.cancelReminder(taskId)
        taskRepository.delete(taskId)
        LiveUpdateService.refresh(appContext)
    }

    /** 删除这一天及之后的所有实例（保留今天之前的记录），并逐个撤销闹钟与通知。 */
    suspend fun deleteTaskFrom(taskId: Long) {
        val removed = taskRepository.deleteSeriesFrom(taskId)
        removed.forEach { id ->
            scheduler.cancelTask(id)
            notifications.cancelReminder(id)
        }
        LiveUpdateService.refresh(appContext)
        if (removed.isNotEmpty()) autoBackup()
    }

    /** 按系列删除整组待办：先逐个撤销闹钟与通知，再一次性删库。 */
    suspend fun deleteSeries(seriesId: Long): Int {
        taskRepository.seriesTaskIds(seriesId).forEach { id ->
            scheduler.cancelTask(id)
            notifications.cancelReminder(id)
        }
        val removed = taskRepository.deleteSeries(seriesId)
        LiveUpdateService.refresh(appContext)
        if (removed > 0) autoBackup()
        return removed
    }

    /**
     * 跨天维护：重复系列按 30 天滚动窗口继续向后补实例；
     * 同时把已过结束日的周期计划里未处理的待办统一结算为跳过。
     */
    suspend fun maintainOnDayChange(today: LocalDate): Int {
        val version = settingsRepository.settings.first().version
        taskRepository.ensureSeriesHorizon(include = { version.isTaskVisible(it) })
        // 带重复规则的常驻待办到期自动回到待完成；待办页隐藏时保持冻结。
        if (version.showTodoPage) {
            taskRepository.revivePermanentTasks(today)
        }
        // 计划页隐藏时，周期计划到期也不做跳过结算。
        val skipped = if (version.showPlansPage) {
            planRepository.skipUnfinishedExpired(today)
        } else {
            0
        }
        if (skipped > 0) {
            scheduler.reschedule(taskRepository.openTasks().filter { version.isTaskVisible(it) })
            LiveUpdateService.refresh(appContext)
        }
        return skipped
    }

    suspend fun applyTemplate(type: TemplateType, date: LocalDate): Int {
        val inserted = taskRepository.applyTemplate(type, date)
        rescheduleVisibleTasks()
        LiveUpdateService.refresh(appContext)
        if (inserted > 0) autoBackup()
        return inserted
    }

    /** 新增待办 / 日程 / 主动规则后静默备份；未设置保存路径时自动跳过。 */
    fun autoBackup() {
        appScope.launch { backupRepository.export(BackupKind.AUTO) }
    }

    /** 导入备份后重建闹钟、日历心跳与后台监听。 */
    private suspend fun onBackupRestored() {
        _exactAlarmAvailable.value = scheduler.canScheduleExact()
        // 旧备份里可能带着损坏的系列关系：恢复后先修好，再按当前窗口补实例。
        val settings = settingsRepository.settings.first()
        taskRepository.repairSeriesLinks()
        taskRepository.ensureSeriesHorizon(include = { settings.version.isTaskVisible(it) })
        if (settings.version.showTodoPage) {
            taskRepository.revivePermanentTasks(LocalDate.now())
        }
        rescheduleVisibleTasks()
        syncBackgroundWatch(settingsRepository.settings.first())
        refreshCalendarNow()
        rescheduleCalendarWatch()
        LiveUpdateService.refresh(appContext)
    }

    suspend fun handleAlarm(
        taskId: Long,
        point: AlarmPoint,
        receivedAt: Long = System.currentTimeMillis()
    ) {
        val now = System.currentTimeMillis()
        val settings = settingsRepository.settings.first()
        val task = taskRepository.task(taskId)
        if (task != null && task.permanent) {
            // 常驻待办不参与时间轴，历史残留闹钟直接撤销。
            scheduler.cancelTask(task.id)
            notifications.cancelReminder(task.id)
            return
        }
        // 闹钟晚到时留痕：receivedAt 是系统投递瞬间，now 是协程真正开跑的时间，
        // 两者分开记录才能判断是“系统晚到”还是“唤醒后处理慢”。
        if (task != null) {
            val expected = when (point) {
                AlarmPoint.PREPARE_START -> task.prepareStartMillis
                AlarmPoint.TASK_START -> task.startMillis
                AlarmPoint.TASK_END -> task.endMillis
            }
            val deliveryLate = receivedAt - expected
            val processLate = now - receivedAt
            when {
                deliveryLate > LATE_ALARM_THRESHOLD_MILLIS -> ReminderTrace.record(
                    task.title.ifBlank { "待办" },
                    "闹钟晚到 ${deliveryLate / 60_000} 分 ${deliveryLate / 1_000 % 60} 秒" +
                        "（系统投递，精确闹钟${if (scheduler.canScheduleExact()) "已开启" else "未开启"}）",
                    false
                )
                processLate > PROCESS_LATE_THRESHOLD_MILLIS -> ReminderTrace.record(
                    task.title.ifBlank { "待办" },
                    "闹钟准时，唤醒后处理延迟 ${processLate / 1_000} 秒",
                    false
                )
            }
        }
        // 版本切换后还可能收到旧闹钟：隐藏模块直接撤销，不改状态、不上岛。
        if (task != null && !settings.version.isTaskVisible(task)) {
            scheduler.cancelTask(taskId)
            notifications.cancelReminder(taskId)
            LiveUpdateService.refresh(appContext)
            return
        }
        if (task != null && task.isOpen) {
            when (point) {
                AlarmPoint.PREPARE_START -> {
                    if (task.status == TaskStatus.IDLE &&
                        task.prepareMinutes > 0 &&
                        now < task.startMillis
                    ) {
                        taskRepository.setStatus(task.id, TaskStatus.PREPARE_WINDOW)
                    }
                    clearAcknowledgedIfNeeded(taskId)
                }
                AlarmPoint.TASK_START -> {
                    if (task.status == TaskStatus.IDLE || task.status == TaskStatus.PREPARE_WINDOW) {
                        taskRepository.setStatus(task.id, TaskStatus.IN_PROGRESS)
                    }
                    // “收到”只压住上一次提醒；真正开始时重新上岛，避免被充电岛顶掉后一直不出现。
                    clearAcknowledgedIfNeeded(taskId)
                }
                AlarmPoint.TASK_END -> {
                    sweepFinishedTasks(refresh = false)
                }
            }
        }

        if (settings.keepAliveEnabled) {
            FloatingKeepAliveService.start(appContext)
        }

        notifications.cancelReminder(taskId)
        LiveUpdateService.refresh(appContext)
        if (task != null && task.isOpen) {
            val stage = when (point) {
                AlarmPoint.PREPARE_START -> "准备"
                AlarmPoint.TASK_START -> "开始"
                AlarmPoint.TASK_END -> "结束"
            }
            ReminderTrace.record(task.title.ifBlank { "待办" }, "已按「$stage」节点刷新上岛", true)
        }
    }

    private suspend fun clearAcknowledgedIfNeeded(taskId: Long) {
        if (settingsRepository.settings.first().acknowledgedTaskId == taskId) {
            settingsRepository.clearAcknowledgedTask(taskId)
        }
    }

    suspend fun refreshAfterBoot() {
        _exactAlarmAvailable.value = scheduler.canScheduleExact()
        sweepFinishedTasks(refresh = false)
        rescheduleVisibleTasks()
        refreshCalendarNow()
        rescheduleCalendarWatch()
        val settings = settingsRepository.settings.first()
        syncBackgroundWatch(settings)
        LiveUpdateService.refresh(appContext)
    }

    suspend fun rescheduleAll() {
        _exactAlarmAvailable.value = scheduler.canScheduleExact()
        rescheduleVisibleTasks()
        // 每日 00:05 的唤醒同时把组件拉到新的一天，不必等下一次点击或 30 分钟轮询。
        CapsuleWidgets.requestUpdate(appContext, 0L, force = true)
    }

    fun dismissSuggestion() {
        _triggerSuggestion.value = null
        notifications.cancelReminder()
    }

    fun scheduleOffsetTick(minutes: Int) = scheduler.scheduleOffsetTick(minutes)

    /**
     * 系统广播唤醒进程后直接投递信号，避免必须等 App 打开。
     * 被唤醒的进程可能在协程结束前被冻结，所以等提醒真正发出
     * （含仲裁窗口）再返回，配合接收器的 goAsync 一起保活。
     */
    suspend fun onExternalSignal(signal: SystemSignal) {
        evaluateSignal(signal)
        arbitrationJob?.join()
    }

    /**
     * WiFi 连接的系统级唤醒（见 WifiSignalSource.setWakeEnabled）。
     * 进程刚被拉起时 SSID 可能还读不到，先补读几次再判断规则。
     */
    suspend fun onWifiWake() {
        ReminderTrace.record("WiFi", "收到系统网络唤醒，开始判断", true)
        val settings = settingsRepository.settings.first()
        if (!settings.version.showReminders) return
        val wifiRules = settings.reminderRules.filter {
            it.enabled && it.type == ReminderTriggerType.WIFI
        }
        if (wifiRules.isEmpty()) {
            ReminderTrace.record("WiFi", "唤醒到达，但没有启用中的 WiFi 规则，跳过", false)
            return
        }
        // 规则指定了 WiFi 名称时，名称读不到就没法判断，先多等一会儿；
        // 「任意 WiFi」则允许在名称读不到时先提醒。
        val adoptWhenUnreadable = wifiRules.any { it.wifiSsid.isBlank() }
        val retries = if (adoptWhenUnreadable) 0 else WAKE_SSID_RETRIES
        var ssid = WifiSsidReader.currentSsid(appContext)
        var attempt = 0
        while (ssid.isEmpty() && attempt < retries) {
            delay(WAKE_SSID_RETRY_DELAY_MILLIS)
            ssid = WifiSsidReader.currentSsid(appContext)
            attempt++
        }
        if (ssid.isEmpty() && !adoptWhenUnreadable) {
            // 指定了 WiFi 名称却读不到名字：多半是后台被系统屏蔽了 SSID
            // （只有「仅在使用中」的定位权限，或没给 Android 13+ 的「附近的设备」）。
            val perm = when {
                WifiSsidReader.hasNearbyPermission(appContext) -> "附近设备已授权"
                WifiSsidReader.hasLocationPermission(appContext) -> "只有定位权限"
                else -> "未授权"
            }
            ReminderTrace.record(
                "WiFi",
                "系统唤醒：读不到网络名（$perm），无法匹配指定 WiFi",
                false
            )
        }
        if (!signals.claimWifiWake(ssid, adoptWhenUnreadable)) {
            ReminderTrace.record(
                "WiFi",
                "系统唤醒：${ssid.ifBlank { "名称不可读" }} 判定为同一次连接，跳过",
                false
            )
            return
        }
        evaluateSignal(SystemSignal(SignalType.WIFI_CONNECTED, detail = ssid))
        arbitrationJob?.join()
    }

    /** 日历轻量心跳：检查即将开始的系统日程，并重新安排下一次精确闹钟。 */
    fun checkCalendarSoon() {
        appScope.launch {
            val settings = settingsRepository.settings.first()
            signals.refreshCalendar(calendarLeadMinutes(settings))
            rescheduleCalendarWatch()
        }
    }

    /** 设置页保存规则后调用，让日历闹钟按新配置重排。 */
    fun onReminderSettingsChanged() {
        appScope.launch {
            signals.refreshWakeableSources()
            refreshCalendarNow()
            rescheduleCalendarWatch()
            syncBackgroundWatch(settingsRepository.settings.first())
        }
    }

    /** 根据保活开关与启用中的后台监听规则，启动或停止前台服务。 */
    fun syncBackgroundWatch() {
        appScope.launch { syncBackgroundWatch(settingsRepository.settings.first()) }
    }

    /** 提醒诊断页使用的运行环境快照。 */
    fun reminderDiagnostics(): ReminderDiagnostics = ReminderDiagnostics(
        notificationsAllowed = NotificationValidator.hasPostPermission(appContext),
        usageAccess = UsageAccess.granted(appContext),
        calendarPermission = signals.calendarPermissionGranted(),
        serviceRunning = FloatingKeepAliveService.isRunning
    )

    /** 只有极客版需要帧率/内存运行时采样；切走后立即停止，不写库也不留后台线程。 */
    private fun syncRuntimeMetrics(settings: AppSettings) {
        if (settings.version.recordsBatteryTimeline) {
            RuntimeMetrics.start(appContext)
        } else {
            RuntimeMetrics.stop()
        }
    }

    private fun syncBackgroundWatch(settings: AppSettings) {
        val needsWatch = settings.version.showReminders &&
            settings.reminderRules.any {
                it.enabled && it.type.needsBackgroundWatch &&
                    (settings.version.showTodoPage || it.action == ReminderActionType.CUSTOM)
            }
        // WiFi 连接没有可唤醒进程的清单广播：只要还有启用的 WiFi 规则，
        // 就常驻一个系统级网络唤醒，进程被回收后也能立刻拉起判断。
        val wifiRuleActive = settings.version.showReminders && settings.reminderRules.any {
            it.enabled && it.type == ReminderTriggerType.WIFI &&
                (settings.version.showTodoPage || it.action == ReminderActionType.CUSTOM)
        }
        signals.setWifiWakeEnabled(wifiRuleActive)
        val needsMetrics = settings.version.showFloatingMetrics && settings.metricOverlayEnabled
        // 极客体验：所有采样都依赖常驻前台服务，即使不显示指标悬浮窗也要跑。
        // 其它版本开启「为极客采样」且高频轮询在跑时，同样常驻以保证数据连续。
        val needsGeek = settings.version.recordsBatteryTimeline ||
            (settings.geekSamplingInOtherVersions && settings.batteryHighFrequencyAlways)
        if (settings.keepAliveEnabled || needsWatch || needsMetrics || needsGeek) {
            FloatingKeepAliveService.start(appContext)
        } else {
            FloatingKeepAliveService.stop(appContext)
            // 没有指标悬浮窗需求时，顺手收掉可能残留的窗口。
            metricOverlay.hide()
        }
    }

    private suspend fun refreshCalendarNow() {
        val settings = settingsRepository.settings.first()
        signals.refreshCalendar(calendarLeadMinutes(settings))
    }

    private fun calendarLeadMinutes(settings: com.capsulepal.app.data.model.AppSettings): Int =
        settings.reminderRules
            .filter { it.type == ReminderTriggerType.CALENDAR_SOON && it.enabled }
            .maxOfOrNull { it.calendarLeadMinutes }
            ?: 15

    /**
     * 有精确闹钟权限时，按「事件开始 - 提前量」定一次闹钟；
     * 没有权限时退化为 15 分钟心跳，仍然保持纯本地检查。
     */
    suspend fun rescheduleCalendarWatch() {
        scheduler.cancelCalendarWatch()
        val settings = settingsRepository.settings.first()
        if (!settings.version.showReminders) return
        val calendarRulesEnabled = settings.reminderRules.any {
            it.type == ReminderTriggerType.CALENDAR_SOON && it.enabled
        }
        if (!calendarRulesEnabled || !signals.calendarPermissionGranted()) return
        val lead = calendarLeadMinutes(settings)
        val event = signals.firstUpcomingCalendarEvent()
        val triggerAt = event?.beginMillis?.minus(lead * 60_000L)
        if (scheduler.canScheduleExact() && triggerAt != null && triggerAt > System.currentTimeMillis()) {
            scheduler.scheduleCalendarEvent(triggerAt)
        } else {
            scheduler.scheduleCalendarTick()
        }
    }

    private fun observeSignals() {
        appScope.launch {
            signals.signals.collect { signal ->
                evaluateSignal(signal)
            }
        }
    }

    private data class ReminderCandidate(
        val suggestion: TriggerSuggestion,
        val signal: SystemSignal
    )

    private val pendingCandidates = mutableListOf<ReminderCandidate>()
    private var arbitrationJob: Job? = null

    /**
     * 3 秒仲裁窗口：同一时间到达的多个触发源先收集起来，只展示优先级最高的一条。
     * 这样「插上电 → 顺便连上 WiFi」不会连弹两次。
     */
    private suspend fun evaluateSignal(signal: SystemSignal) {
        val settings = settingsRepository.settings.first()
        if (!settings.version.showReminders) return
        if (settings.reminderRules.none { it.enabled }) return
        val now = System.currentTimeMillis()
        val today = LocalDate.now()
        val tasks = taskRepository.openTasks()
            .filter { it.date == today || it.date == today.plusDays(1) }
        val suggestions = triggerEngine.evaluate(
            signal = signal,
            tasks = tasks,
            nowMillis = now,
            rules = settings.reminderRules,
            mediaPlaying = signals.mediaPlaying.value,
            mediaSilenceEnabled = settings.mediaSilenceEnabled,
            // 极客体验没有待办模块：关联待办类规则退化为纯自定义提醒。
            allowTaskLink = settings.version.showTodoPage
        )
        if (suggestions.isEmpty()) {
            recordNoSuggestion(signal, settings)
            return
        }
        // 用规则名而不是触发类型名，否则「名叫充电的 WiFi 规则」会被误读成充电提醒。
        val firstRule = settings.reminderRules.firstOrNull { it.id == suggestions.first().ruleId }
        ReminderTrace.record(
            firstRule?.displayName?.ifBlank { null } ?: suggestions.first().type.label,
            "收到触发，生成 ${suggestions.size} 条候选",
            true
        )
        synchronized(pendingCandidates) {
            suggestions.forEach { suggestion ->
                pendingCandidates += ReminderCandidate(suggestion, signal)
            }
        }
        if (arbitrationJob?.isActive == true) return
        arbitrationJob = appScope.launch {
            delay(ARBITRATION_WINDOW_MILLIS)
            val batch = synchronized(pendingCandidates) {
                // 冲突裁决顺序固定：优先级高的先；同优先级按规则 id，保证结果可复现。
                pendingCandidates.sortedWith(
                    compareByDescending<ReminderCandidate> { it.suggestion.priority }
                        .thenBy { it.suggestion.ruleId }
                )
                    .toList()
                    .also { pendingCandidates.clear() }
            }
            showFirstAllowed(batch)
        }
    }

    private suspend fun showFirstAllowed(batch: List<ReminderCandidate>) {
        val settings = settingsRepository.settings.first()
        val now = System.currentTimeMillis()
        // 免打扰时段直接跳过，不消耗每日次数、不写事件去重，
        // 避免夜间把第二天的提醒配额和日历/应用去重状态一起吞掉。
        if (isQuietHours(now, settings)) {
            val title = batch.firstOrNull()?.let { candidate ->
                settings.reminderRules.firstOrNull { it.id == candidate.suggestion.ruleId }
                    ?.displayName
            } ?: batch.firstOrNull()?.suggestion?.ruleName.orEmpty()
            ReminderTrace.record(title, "免打扰时段，已跳过（不消耗次数）", false)
            return
        }

        var allowed: ReminderCandidate? = null
        var allowedTitle = ""
        for (candidate in batch) {
            val rule = settings.reminderRules.firstOrNull {
                it.id == candidate.suggestion.ruleId
            }
            if (rule == null) {
                ReminderTrace.record(
                    candidate.suggestion.ruleName,
                    "规则已被删除，跳过",
                    false
                )
                continue
            }
            val title = rule.displayName.ifBlank { candidate.suggestion.ruleName }
            val gate = settingsRepository.tryConsumeReminder(
                rule = rule,
                cooldownKey = reminderCooldownKey(candidate),
                nowMillis = now,
                globalCooldownMinutes = settings.reminderCooldownMinutes
            )
            if (gate == ReminderPolicy.GateResult.ALLOWED) {
                allowed = candidate
                allowedTitle = title
                ReminderTrace.record(title, "已通过闸门，准备发出", true)
                break
            }
            ReminderTrace.record(title, gate.label, false)
        }

        val chosen = allowed ?: return
        // 同批被压掉的候选：同类型只算重复，直接跳过；不同类型是两条独立规则，
        // 延后一小会儿补发，避免「连 WiFi + 插充电」时 WiFi 提醒被永久吃掉。
        val deferred = mutableListOf<ReminderCandidate>()
        batch.filter { it !== chosen }.forEach { skipped ->
            if (skipped.suggestion.type == chosen.suggestion.type) {
                ReminderTrace.record(
                    skipped.suggestion.ruleName,
                    "同批已有更高优先级提醒（${allowedTitle}），本次跳过",
                    false
                )
            } else {
                ReminderTrace.record(
                    skipped.suggestion.ruleName,
                    "同批被 ${allowedTitle} 抢先，${REQUEUE_DELAY_MILLIS / 1000} 秒后补发",
                    true
                )
                deferred += skipped
            }
        }
        if (deferred.isNotEmpty()) {
            appScope.launch {
                delay(REQUEUE_DELAY_MILLIS)
                showFirstAllowed(deferred)
            }
        }
        _triggerSuggestion.value = chosen.suggestion
        val task = chosen.suggestion.taskId?.let { taskRepository.task(it) }
        val canPost = NotificationValidator.hasPostPermission(appContext)
        notifications.showReminder(chosen.suggestion, task, now)
        ReminderTrace.record(
            allowedTitle,
            if (canPost) "通知已发出" else "未发出：系统通知权限被关闭",
            canPost
        )
    }

    /** 信号到了但没有生成建议时，把原因写进诊断记录。 */
    private fun recordNoSuggestion(signal: SystemSignal, settings: AppSettings) {
        val type = signal.type.toReminderTriggerType() ?: return
        if (settings.reminderRules.none { it.enabled && it.type == type }) return
        val taskLinkedOnly = !settings.version.showTodoPage &&
            settings.reminderRules.none {
                it.enabled && it.type == type && it.action == ReminderActionType.CUSTOM
            }
        val detail = if (taskLinkedOnly) {
            "极客体验版不触发关联待办的规则，切回完整本体后才会响"
        } else if (
            settings.mediaSilenceEnabled &&
            signals.mediaPlaying.value &&
            type != ReminderTriggerType.CALENDAR_SOON
        ) {
            "触发已到达，但正在播放媒体，按“媒体静默”跳过"
        } else if (signal.type == SignalType.WIFI_CONNECTED) {
            if (signal.detail.isBlank()) {
                val perm = when {
                    WifiSsidReader.hasNearbyPermission(appContext) -> "附近设备已授权"
                    WifiSsidReader.hasLocationPermission(appContext) -> "只有定位权限"
                    else -> "未授权"
                }
                "后台读不到网络名（$perm），指定 WiFi 的规则无法判断"
            } else {
                "收到 WiFi 连接（${signal.detail}），但规则条件未匹配"
            }
        } else {
            "触发已到达，但规则条件未匹配（星期/时段/对象/提前量）"
        }
        ReminderTrace.record(type.label, detail, false)
    }

    /**
     * 同一事件 / 待办共用一个去重键：
     * 日历按事件开始时间，应用按包名，有关联待办按待办 id。
     * 充电 / WiFi / 蓝牙 / 耳机不再按事件类型去重，交给全局冷却兜底，
     * 避免不同触发源在冷却期内互相压制。
     */
    private fun reminderCooldownKey(candidate: ReminderCandidate): String? {
        val suggestion = candidate.suggestion
        val signal = candidate.signal
        return ReminderPolicy.cooldownKey(
            eventStartMillis = signal.eventStartMillis,
            appLaunchPackage = signal.detail.takeIf {
                suggestion.type == ReminderTriggerType.APP_LAUNCH && it.isNotBlank()
            },
            taskId = suggestion.taskId
        )
    }

    private fun isQuietHours(nowMillis: Long, settings: AppSettings): Boolean {
        if (!settings.quietHoursEnabled) return false
        return ReminderPolicy.isQuietMinute(
            nowMillis = nowMillis,
            startMinute = settings.quietStartMinute,
            endMinute = settings.quietEndMinute
        )
    }

    private companion object {
        const val ARBITRATION_WINDOW_MILLIS = 3_000L

        /** 同批不同类型被压掉后，隔多久补发（避免两条通知同时响）。 */
        const val REQUEUE_DELAY_MILLIS = 8_000L

        /** 网络唤醒后补读 SSID 的次数与间隔：进程刚拉起时名称常常还读不到。 */
        const val WAKE_SSID_RETRIES = 2
        const val WAKE_SSID_RETRY_DELAY_MILLIS = 600L

        /** 边界很远/没有边界时的最长休眠；醒来只重算，不刷新。 */
        const val BOUNDARY_IDLE_MILLIS = 15 * 60_000L

        /** 距边界多久开始持唤醒锁：覆盖系统把闹钟延后 1~3 分钟的情况。 */
        const val CRITICAL_BOUNDARY_MILLIS = 5 * 60_000L

        /** 唤醒锁在边界之后多留一会儿，确保刷新与通知投递完成。 */
        const val BOUNDARY_WAKE_LOCK_EXTRA_MILLIS = 2 * 60_000L

        /** 单次唤醒锁上限，避免异常路径长时间耗电。 */
        const val BOUNDARY_WAKE_LOCK_MAX_MILLIS = 8 * 60_000L

        /** 闹钟比计划时刻晚超过这么久就记一条诊断。 */
        const val LATE_ALARM_THRESHOLD_MILLIS = 60_000L

        /** 闹钟准时但唤醒后处理耗时超过这么久，也记一条，区分“系统晚到”与“处理慢”。 */
        const val PROCESS_LATE_THRESHOLD_MILLIS = 10_000L
    }
}
