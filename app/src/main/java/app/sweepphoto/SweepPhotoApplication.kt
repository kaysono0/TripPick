package app.sweepphoto

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import app.sweepphoto.diagnostics.CrashReporter
import app.sweepphoto.diagnostics.DiagnosticsExporter
import app.sweepphoto.diagnostics.DiagnosticsPreferences
import app.sweepphoto.diagnostics.EmasCrashReporter
import app.sweepphoto.diagnostics.OperationLog
import app.sweepphoto.media.ThumbnailFetcherFactory
import app.sweepphoto.onboarding.OnboardingPreferences
import app.sweepphoto.media.ThumbnailKeyer
import app.sweepphoto.testing.TestMediaSeeder
import app.sweepphoto.ui.theme.ThemePreferences
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import java.io.File
import kotlin.math.min

class SweepPhotoApplication : Application(), SingletonImageLoader.Factory {

    lateinit var container: AppContainer
        private set

    lateinit var diagnosticsPreferences: DiagnosticsPreferences
        private set
    lateinit var themePreferences: ThemePreferences
        private set
    lateinit var onboardingPreferences: OnboardingPreferences
        private set
    lateinit var operationLog: OperationLog
        private set
    lateinit var diagnosticsExporter: DiagnosticsExporter
        private set
    lateinit var crashReporter: CrashReporter
        private set

    override fun onCreate() {
        super.onCreate()
        diagnosticsPreferences = DiagnosticsPreferences(this)
        themePreferences = ThemePreferences(this)
        onboardingPreferences = OnboardingPreferences(this)
        crashReporter = EmasCrashReporter(
            application = this,
            appKey = BuildConfig.EMAS_APP_KEY,
            appSecret = BuildConfig.EMAS_APP_SECRET,
            rsaPublicKey = BuildConfig.EMAS_RSA_PUBLIC_KEY,
            debug = BuildConfig.DEBUG
        )
        operationLog = OperationLog(
            directory = File(filesDir, "diagnostics"),
            mirror = crashReporter::breadcrumb,
            failureMirror = crashReporter::recordNonFatal
        )
        diagnosticsExporter = DiagnosticsExporter(this, operationLog)
        container = AppContainer(this, operationLog)

        // EMAS preStart is configuration/lifecycle only; Apm.start() is gated by explicit consent.
        crashReporter.preStart()
        operationLog.record(
            "app:start version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        )
        val policy = diagnosticsPreferences.policy()
        if (policy.canStartCrashReporting) {
            crashReporter.startIfAllowed(policy)
        }

        // Warm the local date index while the activity starts; this does not touch photos and
        // does not require media permission.
        container.mediaIndexRepository

        // 云真机等空相册环境专用；正式包该开关为 false，直接返回。
        TestMediaSeeder.seedAsync(this)
    }

    /**
     * Preview-only image loader: thumbnails go through the system MediaStore cache; the original
     * file is not copied into an app disk cache (ADR-0003) and the analysis decoder is not used.
     */
    override fun newImageLoader(context: Context): ImageLoader {
        val memoryClass = getSystemService(ActivityManager::class.java).memoryClass
        val cacheBytes = min(64L * 1024 * 1024, (memoryClass * 0.15 * 1024 * 1024).toLong())
        return ImageLoader.Builder(context)
            .components {
                add(ThumbnailKeyer())
                add(ThumbnailFetcherFactory())
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(cacheBytes)
                    .build()
            }
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }
}
