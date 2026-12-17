package uk.ownterminal.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val SuccessGreen = Color(0xFF1B7A34)
val ErrorRed = Color(0xFFB3261E)
val WarningAmber = Color(0xFF8A5300)
val NeutralGrey = Color(0xFF5F6368)

private val Colors = lightColorScheme(
    primary = Color(0xFF1A4D8F),
    onPrimary = Color.White,
    secondary = Color(0xFF3C5A7A),
    error = ErrorRed,
    background = Color(0xFFFAFAFA),
    surface = Color.White,
)

/** Larger-than-default text throughout: the app is used by someone who is not a phone power-user. */
private val BigType = Typography(
    displayLarge = TextStyle(fontSize = 56.sp, fontWeight = FontWeight.Bold),
    headlineLarge = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 20.sp),
    bodyMedium = TextStyle(fontSize = 18.sp),
    labelLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
)

/** Text on secondary (outlined) buttons: almost as big as the primary button's, but not bold, so the two differ. */
val SecondaryButtonText = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Normal)

@Composable
fun OwnTerminalTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, typography = BigType, content = content)
}
