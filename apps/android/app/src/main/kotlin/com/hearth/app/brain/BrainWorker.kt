package com.hearth.app.brain

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.hearth.core.data.brain.BrainJobs
import com.hearth.core.signals.device.V1Baseline
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * 所有后台任务的统一执行体：输入一个任务名，交给 BrainJobs.run。
 * 大脑暂时不可用（过热、低电量）时退避重试，最多 3 次；其他失败不重试，等下一个周期。
 */
@HiltWorker
class BrainWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val jobs: BrainJobs,
    private val v1: V1Baseline,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val job = inputData.getString(KEY_JOB) ?: return Result.failure()
        return try {
            val msg = jobs.run(job) + if (job == "baseline") "；" + v1.run() else ""
            android.util.Log.i("ODA", "job $job: $msg")
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ODA", "job $job failed: ${e.message}")
            if (e.message?.contains("推迟") == true && runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    companion object {
        const val KEY_JOB = "job"
    }
}
