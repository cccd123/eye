package com.museumglasses.guide

import android.app.Application
import com.museumglasses.guide.data.BackendClient
import com.museumglasses.guide.data.ExhibitRepository
import com.museumglasses.guide.data.GuideService
import com.museumglasses.guide.data.HistoryStore
import com.museumglasses.guide.data.SettingsStore
import com.museumglasses.guide.glasses.CaptureSession
import com.museumglasses.guide.glasses.GlassesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 简单的手动依赖容器（第一版不引入 Hilt）。 */
class AppContainer(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settings = SettingsStore(app)
    val history = HistoryStore(app)
    val exhibits = ExhibitRepository(app)

    @Volatile private var backendUrl: String = BuildConfig.DEFAULT_BACKEND_URL
    val backend = BackendClient { backendUrl }

    val glasses = GlassesManager(app).also { it.init() }
    val capture = CaptureSession(app, glasses)
    val guide = GuideService(backend, settings, history)

    init {
        scope.launch { settings.settings.collect { backendUrl = it.backendUrl } }
        scope.launch { history.load() }
    }
}

class GuideApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
