package app.sweepphoto

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.ui.SweepPhotoRoot
import app.sweepphoto.ui.theme.SweepPhotoTheme
import java.util.Locale

class MainActivity : ComponentActivity() {
    /**
     * The product ships Simplified Chinese text only (DESIGN：初版仅中文), but Material components
     * such as the date pickers follow the *system* locale. The P60 test device is `en-CN`, which
     * rendered an English calendar inside the Chinese day/month dialogs. Pinning this Activity to
     * Chinese keeps every Compose surface (including pickers inside their own dialog windows) in the
     * product language without touching system dialogs or the rest of the device.
     */
    override fun attachBaseContext(newBase: Context) {
        val configuration = Configuration(newBase.resources.configuration).apply {
            setLocale(Locale.SIMPLIFIED_CHINESE)
        }
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        setContent {
            val themeMode by (application as SweepPhotoApplication)
                .themePreferences.themeMode.collectAsStateWithLifecycle()
            SweepPhotoTheme(themeMode = themeMode) {
                SweepPhotoRoot()
            }
        }
    }
}
