package com.aharou.feature.agent.domain.schedule

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao

/**
 * 把「已认领但没跑起来」的定时任务捡起来跑。
 *
 * Worker 派发走内存总线，应用在后台或被杀时没人收，指令会随 `pendingRunPrompt` 落库；
 * 会话层（ViewModel）就绪时扫一遍，直接使用落库的渲染指令。清标记放在执行前：
 * 跑失败也不该再捡一遍，真实结果由 `runScheduledTask` 回写。
 */
class ScheduledPendingRunner(
    private val dao: ScheduledTaskDao,
    private val runScheduledTask: suspend (ScheduledRunRequest) -> Unit,
) {
    suspend fun drain() {
        dao.pendingRuns().forEach { task ->
            val rawSnapshot = task.pendingRunPrompt.orEmpty()
            if (dao.clearPendingRun(task.id, rawSnapshot, System.currentTimeMillis()) != 1) {
                FileLogger.w(TAG, "挂起定时任务未认领，跳过: ${task.id}")
                return@forEach
            }
            val request = ScheduledRunSnapshot.decode(rawSnapshot)
            if (request == null || request.taskId != task.id) {
                FileLogger.w(TAG, "挂起定时任务缺少有效派发快照，跳过: ${task.name}")
                return@forEach
            }
            runScheduledTask(request)
        }
        if (dao.pendingRunsCount() > 0) {
            FileLogger.w(TAG, "捡跑定时任务时仍有挂起未清，下轮会话再试")
        }
    }

    private companion object {
        const val TAG = "ScheduledPendingRunner"
    }
}
