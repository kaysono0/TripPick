package app.sweepphoto.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * 全屏黑底页或深色主题需要浅色系统栏图标，浅色主题页需要深色图标。
 *
 * 页面只声明「当前是深色底」（[DarkSystemBars]），由根层结合当前主题明暗统一写入系统栏外观；
 * 页面离开时 onDispose 复位，回到浅色页不需要各自恢复。
 */
class SystemBarsState internal constructor() {
    internal var dark by mutableStateOf(false)
}

val LocalSystemBarsState = staticCompositionLocalOf<SystemBarsState?> { null }

/** 标记当前页使用深色底。没有根层 provider 时（预览、单测）静默跳过。 */
@Composable
fun DarkSystemBars() {
    val state = LocalSystemBarsState.current ?: return
    DisposableEffect(state) {
        state.dark = true
        onDispose { state.dark = false }
    }
}

@Composable
internal fun SystemBarsEffect(state: SystemBarsState, themeDark: Boolean = false) {
    // 必须在 composition 作用域内读取，SideEffect 的 lambda 里读不会订阅重组，
    // 页面切换或主题切换后外观不会跟着变。
    val effectiveDark = state.dark || themeDark
    val view = LocalView.current
    val window = remember(view) { view.context.findActivity()?.window }
    SideEffect {
        window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !effectiveDark
            isAppearanceLightNavigationBars = !effectiveDark
        }
    }
}

@Composable
internal fun ProvideSystemBarsState(state: SystemBarsState, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSystemBarsState provides state) { content() }
}

private fun Context.findActivity(): Activity? {
    var current = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
