package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class Appearance(val dark: Boolean?, val label: String) {
    SYSTEM(null, "跟随系统"),
    DARK_FIRST(true, "深色"),
    LIGHT_FIRST(false, "浅色"),
    DARK_SECOND(true, "深色"),
    LIGHT_SECOND(false, "浅色");

    fun next(systemDark: Boolean): Appearance = when (this) {
        SYSTEM -> if (systemDark) LIGHT_FIRST else DARK_FIRST
        DARK_FIRST -> LIGHT_SECOND
        LIGHT_FIRST -> DARK_SECOND
        DARK_SECOND, LIGHT_SECOND -> SYSTEM
    }

    companion object {
        fun stored(value: String?): Appearance = entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

internal class AppearanceControl(
    val current: Appearance,
    val systemDark: Boolean,
    val select: (Appearance) -> Unit,
    val cycle: () -> Unit,
) {
    val dark get() = current.dark ?: systemDark
}

@Composable
internal fun rememberAppearance(): AppearanceControl {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("appearance", 0) }
    var mode by remember(prefs) { mutableStateOf(Appearance.stored(prefs.getString("mode", null))) }
    val systemDark = isSystemInDarkTheme()
    fun choose(next: Appearance) {
        mode = next
        prefs.edit().putString("mode", mode.name).apply()
    }
    return AppearanceControl(mode, systemDark, ::choose) { choose(mode.next(systemDark)) }
}

@Composable
internal fun AppearanceSetting(appearance: AppearanceControl) {
    val icon = when (appearance.current.dark) {
        null -> Icons.Outlined.Monitor
        true -> Icons.Outlined.DarkMode
        false -> Icons.Outlined.LightMode
    }
    SettingsEntry("页面样式", appearance.current.label, icon, trailingIcon = Icons.Outlined.SwapHoriz) {
        appearance.cycle()
    }
}

internal val LocalDarkAppearance = staticCompositionLocalOf { false }
internal val TimeTypography = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
internal val ReadingTitleTypography = TextStyle(fontFamily = FontFamily.Serif, fontSize = 24.sp, lineHeight = 32.sp)

private val Light = lightColorScheme(
    primary = Color(0xff285d96), onPrimary = Color(0xfffdfdfc),
    primaryContainer = Color(0xffeaf2fa), onPrimaryContainer = Color(0xff234e79),
    secondary = Color(0xff677686), onSecondary = Color.White,
    secondaryContainer = Color(0xfff2f5f7), onSecondaryContainer = Color(0xff285d96),
    tertiary = Color(0xff96663e), onTertiary = Color.White,
    tertiaryContainer = Color(0xfff7f3ee), onTertiaryContainer = Color(0xff774925),
    background = Color(0xfffdfdfc), onBackground = Color(0xff142537),
    surface = Color(0xfffdfdfc), onSurface = Color(0xff142537),
    surfaceVariant = Color(0xfff2f5f7), onSurfaceVariant = Color(0xff677686),
    surfaceContainerLowest = Color(0xffffffff), surfaceContainerLow = Color(0xfff8fafb),
    surfaceContainer = Color(0xfff2f5f7), surfaceContainerHigh = Color(0xffe8ecef),
    surfaceContainerHighest = Color(0xfff2f5f7),
    outline = Color(0xff77899b), outlineVariant = Color(0xffe8ecef),
    error = Color(0xff983c2d), onError = Color.White,
    errorContainer = Color(0xfff7ddd4), onErrorContainer = Color(0xff61261a),
)

private val Dark = darkColorScheme(
    primary = Color(0xffa9d4ff), onPrimary = Color(0xff133353),
    primaryContainer = Color(0xff253b53), onPrimaryContainer = Color(0xffb7dafa),
    secondary = Color(0xffa5b6c9), onSecondary = Color(0xff203146),
    secondaryContainer = Color(0xff1c2b3c), onSecondaryContainer = Color(0xffb7dafa),
    tertiary = Color(0xffe5b689), onTertiary = Color(0xff452519),
    tertiaryContainer = Color(0xff2a2d33), onTertiaryContainer = Color(0xfff0c39e),
    background = Color(0xff111c29), onBackground = Color(0xffebf1f6),
    surface = Color(0xff111c29), onSurface = Color(0xffebf1f6),
    surfaceVariant = Color(0xff1c2b3c), onSurfaceVariant = Color(0xffa5b6c9),
    surfaceContainerLowest = Color(0xff0e1722), surfaceContainerLow = Color(0xff162333),
    surfaceContainer = Color(0xff1c2b3c), surfaceContainerHigh = Color(0xff223348),
    surfaceContainerHighest = Color(0xff1c2b3c),
    outline = Color(0xff8196aa), outlineVariant = Color(0xff283848),
    error = Color(0xfff4b2a3), onError = Color(0xff581f19),
    errorContainer = Color(0xff4b2724), onErrorContainer = Color(0xffffd4c9),
)

private val ReadingTypography = Typography(
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 25.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 30.sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
)

@Composable
internal fun AssistantTheme(dark: Boolean, reducedMotion: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDarkAppearance provides dark, LocalReducedMotion provides (reducedMotion || !android.animation.ValueAnimator.areAnimatorsEnabled())) {
        MaterialTheme(
            colorScheme = if (dark) Dark else Light,
            typography = ReadingTypography,
            shapes = Shapes(
                small = RoundedCornerShape(10.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(22.dp),
            ),
            content = content,
        )
    }
}
