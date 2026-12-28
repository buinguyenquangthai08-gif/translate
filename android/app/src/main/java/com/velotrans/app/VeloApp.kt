package com.velotrans.app

import android.app.Application
import android.content.ComponentCallbacks2
import com.velotrans.app.core.NativeBridge
import com.velotrans.app.core.OcrManager
import com.velotrans.app.core.PrefsManager
import com.velotrans.app.core.TtsHelper

/**
 * Manual lightweight AppContainer DI (zero Hilt/Dagger, zero NotificationChannel/FGS bloat).
 */
class VeloApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            container.ocrManager.closeIdleRecognizers(forceAll = true)
            container.ttsHelper.shutdown()
        }
    }

    class AppContainer(app: Application) {
        val prefs: PrefsManager = PrefsManager(app)
        val nativeBridge: NativeBridge = NativeBridge(app, prefs)
        val ocrManager: OcrManager = OcrManager(prefs, nativeBridge)
        val ttsHelper: TtsHelper = TtsHelper(app)
    }
}
