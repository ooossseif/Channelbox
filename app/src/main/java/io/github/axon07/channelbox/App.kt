package io.github.axon07.channelbox

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import io.github.axon07.channelbox.data.AppDatabase
import io.github.axon07.channelbox.data.NetworkSettings
import io.github.axon07.channelbox.data.Recorder
import io.github.axon07.channelbox.data.RecordingStorage
import io.github.axon07.channelbox.data.SettingsStore
import io.github.axon07.channelbox.data.TvRepository
import io.github.axon07.channelbox.data.Updater
import io.github.axon07.channelbox.data.UserAgent
import io.github.axon07.channelbox.data.createHttpClient
import io.github.axon07.channelbox.system.RefreshWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class App : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        io.github.axon07.channelbox.system.CrashLog.install(this)
        val settings = SettingsStore(this)
        // Settings are read once here (one disk read): network options (proxy, DNS, user agent –
        // changing them restarts the app) and the language, before the first screen draws.
        val startup = runBlocking { settings.current() }
        val network = startup.network
        UserAgent.apply(network.userAgent)
        container = AppContainer(this, settings, network)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        runCatching {
            val code = startup.language
            if (code != "en") io.github.axon07.channelbox.ui.I18n.load(this, code)
        }
        scope.launch {
            container.settings.current().let { RefreshWorker.schedule(this@App, it.refreshHours, it.guideRefreshHours) }
            container.recorder.tidyUp()
        }
        // "Start when the box wakes up": the screen-on broadcast only reaches running apps, so it's
        // listened for here (the app is kept around in the background on most boxes).
        val wake = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                scope.launch {
                    if (container.settings.current().startOnWake) {
                        io.github.axon07.channelbox.system.SetTopBox.bringToFront(this@App, listOf(1_500L, 2_500L, 4_000L))
                    }
                }
            }
        }
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(wake, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(wake, filter)
    }

    /**
     * Logos and posters go through the app's HTTP client (proxy / DNS / user agent) and are kept on
     * the device, so each picture is downloaded once. Many IPTV image servers send "don't cache"
     * headers, which would otherwise make every scroll download them again; those are ignored.
     * The cache is capped (small devices) and Android may clear it when space runs low.
     */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            // Posters come from slow servers: more downloads at once, and give up sooner on stuck ones.
            .okHttpClient {
                container.http.newBuilder()
                    .dispatcher(okhttp3.Dispatcher().apply {
                        maxRequests = 64
                        maxRequestsPerHost = 16
                    })
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
            }
            .respectCacheHeaders(false)
            // Pictures without transparency use half the memory (cheap boxes have very little).
            .allowRgb565(true)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() } // posters & logos in RAM
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("images"))
                    // Logos and posters already seen; 50 MB holds thousands and leaves room on 8 GB boxes.
                    .maxSizeBytes(50L * 1024 * 1024)
                    .build()
            }
            .build()
}

/** Hand-rolled dependency container — small enough that a DI framework isn't worth it. */
class AppContainer(context: Context, val settings: SettingsStore, val startupNetwork: NetworkSettings) {
    val database = AppDatabase.create(context)
    val http = createHttpClient(startupNetwork)
    val repository = TvRepository(database, settings, http).also {
        // Stalker channels, movies and episodes get a fresh portal link when they're played.
        io.github.axon07.channelbox.data.StreamResolver.stalker = it.stalker
    }
    val storage = RecordingStorage(context, http, settings)
    val recorder = Recorder(context, database, http, storage)
    val updater = Updater(context, http)
    /** Viewer profiles for the phone remote. */
    val profiles = io.github.axon07.channelbox.system.ProfileStore(context)
    val backup = io.github.axon07.channelbox.data.Backup(context, database, settings, profiles)
    /** Movies and episodes saved to a USB stick. */
    val downloads = io.github.axon07.channelbox.data.Downloads(context, http)

    /**
     * The phone remote's web server. It runs as long as the app does; the screen attaches the full
     * remote while it's open, and otherwise a request just brings Channelbox to the front.
     */
    val remote = io.github.axon07.channelbox.system.RemoteServer(context.applicationContext, profiles).also { it.start() }

    /** Multi-TV sync of profiles and progress (off until two TVs are linked). */
    val sync = io.github.axon07.channelbox.system.TvSync(context.applicationContext, profiles, remote, http).also { it.start() }

    /** TV volume through the box's Android TV Remote Service (paired once from the phone page). */
    val tvLink = io.github.axon07.channelbox.system.TvRemoteLink(context.filesDir.resolve("tvremote")) {
        listOfNotNull("127.0.0.1", io.github.axon07.channelbox.system.PhoneLink.lanAddress()?.hostAddress).distinct()
    }
}

val Context.container: AppContainer get() = (applicationContext as App).container
