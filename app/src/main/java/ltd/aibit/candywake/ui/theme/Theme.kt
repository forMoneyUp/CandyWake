package ltd.aibit.candywake.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.activity.compose.LocalActivity

import ltd.aibit.candywake.datastore.Appearance
internal val LocalAppearance = staticCompositionLocalOf { Appearance.SYSTEM }
internal val LocalNight = staticCompositionLocalOf { false }
internal val switchOff: Color @Composable get() = if (LocalNight.current) Color(0xFF454545) else Color(0xFFE9E9EB)

@Composable
fun Wol4Theme(mode: Appearance = Appearance.SYSTEM, content: @Composable () -> Unit) {
    val night = when (mode) {
        Appearance.SYSTEM -> isSystemInDarkTheme()
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }
    val window = LocalActivity.current?.window
    val view = LocalView.current
    DisposableEffect(window, view, night) {
        window?.let {
            WindowCompat.getInsetsController(it, view).apply {
                isAppearanceLightStatusBars = !night
                isAppearanceLightNavigationBars = !night
            }
        }
        onDispose { }
    }
    CompositionLocalProvider(LocalNight provides night, LocalAppearance provides mode) {
        val scheme = if (night) Night else Day
        MaterialTheme(colorScheme = scheme, typography = Typography) {
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides scheme.onBackground, content = content)
        }
    }
}
