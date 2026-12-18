package ltd.aibit.candywake.ui.theme

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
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

internal val SwitchGreen = Color(0xFF34C759)
// 不随外观模式变化的固定配色
internal val MenuBackground = Color(0xFF3D3D3D)
internal val MenuText = Color.White
internal val MenuDivider = Color(0xFF484848)
internal val MenuDanger = Color(0xFFFF8181)
internal val Day = lightColorScheme(
    primary = Color(0xFF2866D4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE8FF),
    onPrimaryContainer = Color(0xFF143C79),
    background = Color(0xFFF0F0F0),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF171717),
    onBackground = Color(0xFF171717),
    onSurfaceVariant = Color(0xFF666666),
    surfaceVariant = Color(0xFFF3F3F3),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFF3F3F3),
    outlineVariant = Color(0xFFF5F5F5),
    outline = Color(0xFF999999),
    secondary = Color(0xFF2866D4),
    secondaryContainer = Color(0xFFDCE8FF),
    onSecondaryContainer = Color(0xFF143C79),
    tertiary = Color(0xFF267543),
    error = Color(0xFFC12727),
    inverseSurface = Color(0xFF303136),
    inverseOnSurface = Color(0xFFFFFFFF),
)

internal val Night = darkColorScheme(
    primary = Color(0xFF82B1FF),
    onPrimary = Color(0xFF102548),
    primaryContainer = Color(0xFF243958),
    onPrimaryContainer = Color(0xFFDFEAFF),
    background = Color(0xFF121212),
    surface = Color(0xFF202124),
    onSurface = Color(0xFFF0F0F0),
    onBackground = Color(0xFFF0F0F0),
    onSurfaceVariant = Color(0xFFB9B9BC),
    surfaceVariant = Color(0xFF2C2D30),
    surfaceContainer = Color(0xFF202124),
    surfaceContainerHigh = Color(0xFF202124),
    surfaceContainerHighest = Color(0xFF2C2D30),
    outlineVariant = Color(0xFF303136),
    outline = Color(0xFFAAAAAA),
    secondary = Color(0xFF82B1FF),
    secondaryContainer = Color(0xFF243958),
    onSecondaryContainer = Color(0xFFDFEAFF),
    tertiary = Color(0xFF71CF92),
    error = Color(0xFFFF8181),
    inverseSurface = Color(0xFFE4E4E7),
    inverseOnSurface = Color(0xFF202124),
)

val Typography = Typography(
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.5.sp
    )
)
