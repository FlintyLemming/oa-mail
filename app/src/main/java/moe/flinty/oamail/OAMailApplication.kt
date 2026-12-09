package moe.flinty.oamail

import android.app.Application
import androidx.work.Configuration
import moe.flinty.oamail.core.AppContainer

class OAMailApplication : Application(), Configuration.Provider {
    lateinit var container: AppContainer
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(container.workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.prewarmColdStart()
    }
}
