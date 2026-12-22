package app.fickserver

import android.app.Application
import android.content.Context
import app.fickserver.data.Settings
import app.fickserver.service.ServerManager

class App : Application() {
    val settings by lazy { Settings(this) }
    val servers by lazy { ServerManager(this, settings) }
}

val Context.app get() = applicationContext as App
