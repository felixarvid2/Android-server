package app.fickserver

import android.app.Application
import android.content.Context
import app.fickserver.data.Settings
import app.fickserver.service.ProgramManager
import app.fickserver.service.PublicAccess
import app.fickserver.service.ServerManager

class App : Application() {
    val settings by lazy { Settings(this) }
    val publicAccess by lazy { PublicAccess(settings) }
    val servers by lazy { ServerManager(this, settings, publicAccess) }
    val programs by lazy { ProgramManager(this, settings, publicAccess) }
}

val Context.app get() = applicationContext as App
