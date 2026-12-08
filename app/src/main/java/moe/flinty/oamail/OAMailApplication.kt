package moe.flinty.oamail

import android.app.Application
import moe.flinty.oamail.core.AppContainer

class OAMailApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
