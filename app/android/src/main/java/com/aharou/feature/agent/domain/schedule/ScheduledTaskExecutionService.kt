package com.aharou.feature.agent.domain.schedule

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aharou.MainActivity
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.data.local.entity.ScheduledTaskEntity
import com.aharou.feature.agent.domain.runner.AgentTurnRequest
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.agent.domain.workflow.AgentTurnTrigger
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 到点的自动化任务的后台执行者。
 *
 * 任务到点时主界面可能不在前台（甚至进程刚被拉起），ViewModel 收不到运行请求；
 * Worker 这时启动本服务，服务用自己的作用域调 [AgentTurnRunner] 把任务跑完——
 * 与 QQ/微信机器人后台回消息、语音通话后台回合同一套无界面执行链路。
 * 跑完（或失败）即 stopSelf，通知栏的前台通知随之消失。
 */
@AndroidEntryPoint
class ScheduledTaskExecutionService : Service() {

    @Inject
    lateinit var agentTurnRunner: AgentTurnRunner

    @Inject
    lateinit var sessionUseCase: SessionUseCase

    @Inject
    lateinit var scheduledTaskDao: ScheduledTaskDao

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val runs = ScheduledTaskRunState()

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        runs.started(startId)
        val taskId = intent?.getStringExtra(EXTRA_TASK_ID) ?: run {
            FileLogger.w(TAG, "自动化任务服务缺少 taskId，直接停止")
            runs.finished(startId)?.let { stopSelfResult(it) }
            return START_NOT_STICKY
        }
        val taskName = intent.getStringExtra(EXTRA_TASK_NAME) ?: taskId
        val renderedPrompt = intent.getStringExtra(EXTRA_RENDERED_PROMPT)
        val expectedRunCount = intent.getIntExtra(EXTRA_EXPECTED_RUN_COUNT, -1)
        val requestSnapshotProvided = intent.getBooleanExtra(EXTRA_REQUEST_SNAPSHOT, false)
        val requestTargetSessionId = intent.getStringExtra(EXTRA_TARGET_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
        val requestWorkspacePath = intent.getStringExtra(EXTRA_WORKSPACE_PATH)

        startForegroundWithNotification(taskName)
        serviceScope.launch {
            try {
                runTask(
                    taskId,
                    taskName,
                    renderedPrompt,
                    expectedRunCount,
                    requestSnapshotProvided,
                    requestTargetSessionId,
                    requestWorkspacePath,
                )
            } finally {
                runs.finished(startId)?.let { stopSelfResult(it) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runTask(
        taskId: String,
        taskNameHint: String,
        renderedPrompt: String?,
        expectedRunCount: Int,
        requestSnapshotProvided: Boolean,
        requestTargetSessionId: String?,
        requestWorkspacePath: String?,
    ) {
        val terminal = ScheduledTaskTerminalState()
        var taskName = taskNameHint
        var shouldRecordOutcome = true
        try {
            val task = scheduledTaskDao.getById(taskId)
            val runCountMatches = task?.let {
                expectedRunCount > 0 && it.runCount == expectedRunCount
            } == true
            if (
                task == null || task.lastRunAt == null || !runCountMatches ||
                (!task.enabled && task.scheduleType != ScheduledTaskEntity.TYPE_ONCE)
            ) {
                shouldRecordOutcome = false
                FileLogger.i(TAG, "自动化任务已删除、停用或过期，忽略旧Intent: $taskId")
                return
            }
            taskName = task.name
            val selectedSessionId = if (requestSnapshotProvided) {
                requestTargetSessionId
            } else {
                task.targetSessionId?.takeIf { it.isNotBlank() }
            }
            val selectedSession = selectedSessionId?.let { sessionUseCase.getSessionById(it) }
            if (selectedSessionId != null && selectedSession == null) {
                terminal.failed()
                FileLogger.w(TAG, "自动化任务目标会话不存在，终止执行: $taskName")
                return
            }
            val requestedWorkspacePath = if (requestSnapshotProvided) {
                requestWorkspacePath
            } else {
                task.workspacePath
            }
            if (
                requestSnapshotProvided && selectedSession != null &&
                selectedSession.workspacePath != requestedWorkspacePath
            ) {
                terminal.failed()
                FileLogger.w(TAG, "自动化任务目标会话工作区已变化，忽略旧快照: $taskName")
                return
            }
            val workspacePath = selectedSession?.workspacePath ?: requestedWorkspacePath
            if (workspacePath.isNullOrBlank()) {
                terminal.failed()
                FileLogger.w(TAG, "Scheduled task workspace is missing: $taskName")
                return
            }
            val sessionId = selectedSessionId
                ?: agentTurnRunner.ensureSession(workspacePath)
            val effectiveRoot = workspacePath
            agentTurnRunner.run(
                AgentTurnRequest(
                    sessionId = sessionId,
                    text = renderedPrompt ?: task.prompt,
                    projectRoot = effectiveRoot,
                    isAutoTrigger = true,
                    trigger = AgentTurnTrigger.SCHEDULED_TASK,
                    skipTitleUpdate = true,
                )
            ).collect { event ->
                terminal.accept(event)
                when (event) {
                    is AgentEvent.Failed -> FileLogger.w(TAG, "自动化任务执行失败: $taskName - ${event.error}")
                    else -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            terminal.failed()
            throw cancelled
        } catch (e: Exception) {
            terminal.failed()
            FileLogger.e(TAG, "自动化任务服务执行异常: $taskName", e)
        } finally {
            if (shouldRecordOutcome) {
                withContext(NonCancellable) {
                    runCatching {
                        scheduledTaskDao.recordOutcome(taskId, terminal.outcome, System.currentTimeMillis())
                    }.onFailure { FileLogger.w(TAG, "回写自动化任务结果失败: $taskName", it) }
                }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Android 8+ 要求通知频道先建后用，否则 startForeground 抛 Bad notification 直接崩。 */
    private fun ensureChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.scheduled_task_service_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun startForegroundWithNotification(taskName: String) {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(taskName),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }.onFailure { FileLogger.e(TAG, "启动自动化任务前台通知失败", it) }
    }

    private fun buildNotification(taskName: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScheduledTaskExecutionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.scheduled_task_service_title))
            .setContentText(taskName)
            .setOngoing(true)
            .setContentIntent(tapIntent)
            .addAction(0, getString(R.string.im_service_stop), stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "ScheduledTaskExecutionService"
        private const val CHANNEL_ID = "aharou_scheduled_task_execution"
        private const val NOTIFICATION_ID = 42

        const val ACTION_STOP = "com.aharou.agent.action.SCHEDULED_TASK_STOP"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_TASK_NAME = "task_name"
        const val EXTRA_RENDERED_PROMPT = "rendered_prompt"
        const val EXTRA_EXPECTED_RUN_COUNT = "expected_run_count"
        const val EXTRA_REQUEST_SNAPSHOT = "request_snapshot"
        const val EXTRA_TARGET_SESSION_ID = "target_session_id"
        const val EXTRA_WORKSPACE_PATH = "workspace_path"

        /** Worker 投递失败时启动本服务；Android 8+ 必须走 startForegroundService. */
        fun start(
            context: Context,
            request: ScheduledRunRequest,
            expectedRunCount: Int,
        ) {
            val intent = Intent(context, ScheduledTaskExecutionService::class.java).apply {
                putExtra(EXTRA_TASK_ID, request.taskId)
                putExtra(EXTRA_TASK_NAME, request.taskName)
                putExtra(EXTRA_RENDERED_PROMPT, request.prompt)
                putExtra(EXTRA_EXPECTED_RUN_COUNT, expectedRunCount)
                putExtra(EXTRA_REQUEST_SNAPSHOT, true)
                putExtra(EXTRA_TARGET_SESSION_ID, request.targetSessionId)
                putExtra(EXTRA_WORKSPACE_PATH, request.workspacePath)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
