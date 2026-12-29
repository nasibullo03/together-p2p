package dev.together.p2p.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

val RubyRose = Color(0xFFE11D48)
val RubyRoseDeep = Color(0xFF9F1239)
val SoftBlushBg = Color(0xFFFFF9F8)
val PetalSurface = Color(0xFFFDF2F4)
val RoseCardContainer = Color(0xFFFFE4E6)
val WarmPlumText = Color(0xFF2A1520)
val MutedPlumText = Color(0xFF6E5863)

val VelvetPlumDark = Color(0xFF130D11)
val VelvetSurfaceDark = Color(0xFF1F151C)
val VelvetVariantDark = Color(0xFF2C1D27)
val VelvetRoseLight = Color(0xFFFB7185)
val VelvetPillText = Color(0xFFFFE4E6)

val EmeraldOnline = Color(0xFF16A34A)
val SapphireSelf = Color(0xFF2563EB)
val AmberConnecting = Color(0xFFD97706)

private val RomanticLightColors = lightColorScheme(
    primary = RubyRose,
    onPrimary = Color.White,
    primaryContainer = RoseCardContainer,
    onPrimaryContainer = RubyRoseDeep,
    secondary = RubyRoseDeep,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFCE7F3),
    onSecondaryContainer = Color(0xFF831843),
    tertiary = SapphireSelf,
    onTertiary = Color.White,
    background = SoftBlushBg,
    onBackground = WarmPlumText,
    surface = SoftBlushBg,
    onSurface = WarmPlumText,
    surfaceVariant = PetalSurface,
    onSurfaceVariant = MutedPlumText,
    outline = Color(0xFFE9CCD4),
    outlineVariant = Color(0xFFF5DDE3),
)

private val RomanticDarkColors = darkColorScheme(
    primary = VelvetRoseLight,
    onPrimary = Color(0xFF4C0519),
    primaryContainer = Color(0xFF701A36),
    onPrimaryContainer = VelvetPillText,
    secondary = Color(0xFFF472B6),
    onSecondary = Color(0xFF500724),
    secondaryContainer = Color(0xFF4A1931),
    onSecondaryContainer = Color(0xFFFCE7F3),
    tertiary = Color(0xFF60A5FA),
    onTertiary = Color(0xFF0F172A),
    background = VelvetPlumDark,
    onBackground = Color(0xFFFAF0F3),
    surface = VelvetPlumDark,
    onSurface = Color(0xFFFAF0F3),
    surfaceVariant = VelvetVariantDark,
    onSurfaceVariant = Color(0xFFD6BCC7),
    outline = Color(0xFF573B4B),
    outlineVariant = Color(0xFF3E2935),
)

private val TogetherTypography = Typography(
    headlineLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 24.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
)

private val TogetherShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
)

@Composable
fun TogetherTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeMode: String = "SYSTEM",
    content: @Composable () -> Unit,
) {
    val resolvedDark = when (themeMode) {
        "DARK" -> true
        "LIGHT" -> false
        else -> darkTheme
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context.findActivity()
            if (activity != null) {
                val controller = WindowCompat.getInsetsController(activity.window, view)
                controller.isAppearanceLightStatusBars = !resolvedDark
                controller.isAppearanceLightNavigationBars = !resolvedDark
            }
        }
    }
    MaterialTheme(
        colorScheme = if (resolvedDark) RomanticDarkColors else RomanticLightColors,
        typography = TogetherTypography,
        shapes = TogetherShapes,
        content = content,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
