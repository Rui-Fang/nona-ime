package online.rayf.nonaime

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.Process
import androidx.core.content.edit
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.LocalDiagLogger
import online.rayf.nonaime.data.elapsedMs
import online.rayf.nonaime.input.candidates.OfflineEmojiCatalog
import online.rayf.nonaime.input.keyboard.TouchDriftStore
import kotlinx.coroutines.plus
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.clipboard.CommonPhraseManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.input.voice.LocalVoiceEngine
import online.rayf.nonaime.ui.main.LogActivity
import online.rayf.nonaime.utils.AppUtil
import online.rayf.nonaime.utils.defaultPrefs
import online.rayf.nonaime.utils.setupForest
import online.rayf.nonaime.utils.startActivity
import online.rayf.nonaime.utils.userManager
import timber.log.Timber
import kotlin.system.exitProcess

class NonaApplication : Application() {

    val coroutineScope = MainScope() + CoroutineName("NonaApplication")

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SHUTDOWN) return
            Timber.d("Device shutting down, flushing Nona user store...")
            NonaEngineManager.flushUserStore("shutdown")
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_UNLOCKED) return
            if (!isDirectBootMode) return
            Timber.d("Device unlocked, restarting into normal storage mode")
            NonaEngineManager.shutdown()
            AppUtil.exit()
        }
    }

    var isDirectBootMode = false
        private set

    val directBootAwareContext: Context
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isDirectBootMode) {
            createDeviceProtectedStorageContext()
        } else {
            applicationContext
        }

    override fun onCreate() {
        val start = System.nanoTime()
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !userManager.isUserUnlocked) {
            isDirectBootMode = true
            registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        }
        val ctx = directBootAwareContext

        if (!BuildConfig.DEBUG) {
            Thread.setDefaultUncaughtExceptionHandler { _, e ->
                val crashTime = System.currentTimeMillis()
                val sp = ctx.defaultPrefs()
                val lastCrashTime = sp.getLong("last_crash_time", -1L)
                sp.edit(commit = true) { putLong("last_crash_time", crashTime) }
                if (crashTime - lastCrashTime <= 10_000L) {
                    exitProcess(10)
                }
                startActivity<LogActivity> {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    putExtra(LogActivity.FROM_CRASH, true)
                    val trace = e.stackTraceToString().let {
                        if (it.length > MAX_STACKTRACE_SIZE) it.take(MAX_STACKTRACE_SIZE) + "<truncated>" else it
                    }
                    putExtra(LogActivity.CRASH_STACK_TRACE, trace)
                }
                exitProcess(10)
            }
        }

        instance = this
        val sharedPrefs = ctx.defaultPrefs()
        Timber.setupForest(verbose = sharedPrefs.getBoolean("verbose_log", false))

        NonaPrefs.init(sharedPrefs)
        NonaPrefs.getInstance().internal.pid.apply {
            val currentPid = Process.myPid()
            lastPid = getValue()
            sharedPrefs.edit { putInt(key, currentPid) }
        }
        LocalDiagLogger.init(applicationContext)
        coroutineScope.launch(Dispatchers.IO) {
            NonaEngineManager.ensureInitialized(applicationContext)
        }
        coroutineScope.launch(Dispatchers.IO) {
            if (!isDirectBootMode) TouchDriftStore.ensureLoadedAsync(applicationContext)
            InputFeedbacks.warmupAsync()
            OfflineEmojiCatalog.warmup()
        }
        ClipboardManager.init(ctx)
        CommonPhraseManager.init(ctx)
        ThemeManager.init(resources.configuration)
        registerReceiver(shutdownReceiver, IntentFilter(Intent.ACTION_SHUTDOWN))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isDirectBootMode) {
            coroutineScope.launch(Dispatchers.IO) {
                NonaPrefs.getInstance().syncToDeviceProtectedStorage(ctx)
            }
        }
        LocalDiagLogger.logPerf("app_create", elapsedMs(start))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ThemeManager.onSystemPaletteChange(newConfig)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        LocalDiagLogger.logPerf("trim_memory", -1.0, "level" to level)
        if (level >= TRIM_MEMORY_UI_HIDDEN ||
            level == TRIM_MEMORY_RUNNING_LOW ||
            level == TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            LocalVoiceEngine.unloadIfIdle("onTrimMemory($level)")
            NonaEngineManager.markWarmupNeeded()
            NonaEngineManager.flushUserStoreAsync("trim_memory")
        } else if (level == TRIM_MEMORY_RUNNING_MODERATE) {
            LocalVoiceEngine.unloadOfflineIfIdle("onTrimMemory_moderate")
        }
    }

    companion object {
        private var lastPid: Int? = null
        private var instance: NonaApplication? = null

        fun getInstance(): NonaApplication =
            instance ?: throw IllegalStateException("NonaApplication has not been created!")

        fun getLastPid(): Int? = lastPid

        private const val MAX_STACKTRACE_SIZE = 128000
    }
}
