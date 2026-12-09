package moe.flinty.oamail.prefetch

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters

class OAMailWorkerFactory(
    private val dependenciesProvider: () -> PrefetchWorkerDependencies,
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = when (workerClassName) {
        PrefetchWorker::class.java.name -> PrefetchWorker(
            appContext = appContext,
            workerParams = workerParameters,
            dependencies = dependenciesProvider(),
        )
        else -> null
    }
}
