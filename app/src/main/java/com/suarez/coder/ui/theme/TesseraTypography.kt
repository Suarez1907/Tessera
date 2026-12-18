package com.suarez.coder.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.unit.sp
import com.suarez.coder.R

/**
 * Tessera Editorial Typography System:
 * - Plus Jakarta Sans for expressive, airy headings and fluid prose
 * - JetBrains Mono strictly for code blocks, diffs, and `tnum` tabular numeric metrics
 */
object TesseraFonts {
    // Fontlar APK'ya gömülü (SIL Open Font License, bkz. assets/licenses/OFL-*.txt). Eskiden Google Play Services
    // indirilebilir fontları kullanılıyordu; sertifika dizisi geçersiz olduğu için sistem fontuna düşülüyordu.
    val Display: FontFamily = FontFamily(
        Font(R.font.plus_jakarta_sans_400, FontWeight.Normal),
        Font(R.font.plus_jakarta_sans_500, FontWeight.Medium),
        Font(R.font.plus_jakarta_sans_600, FontWeight.SemiBold),
        Font(R.font.plus_jakarta_sans_700, FontWeight.Bold),
    )

    val Body: FontFamily = Display

    val Mono: FontFamily = FontFamily(
        Font(R.font.jetbrains_mono_400, FontWeight.Normal),
        Font(R.font.jetbrains_mono_500, FontWeight.Medium),
        Font(R.font.jetbrains_mono_600, FontWeight.SemiBold),
    )
}

object TesseraTypographyTokens {
    const val SECONDARY_ALPHA = 0.55f

    val ScreenTitle = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.5).sp,
    )

    /** Empty-state greeting. Larger than [ScreenTitle] and tighter, so it reads as a hero line. */
    val Greeting = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.6).sp,
    )

    val HeroMetric = TextStyle(
        fontFamily = TesseraFonts.Mono,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum",
    )

    val ChatResponse = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 15.5.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
    )

    val NumericSmall = TextStyle(
        fontFamily = TesseraFonts.Mono,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )

    val NumericMicro = TextStyle(
        fontFamily = TesseraFonts.Mono,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum",
    )
}

val TesseraMaterialTypography: Typography = Typography(
    headlineLarge = TesseraTypographyTokens.ScreenTitle.copy(fontSize = 28.sp, lineHeight = 34.sp),
    headlineMedium = TesseraTypographyTokens.ScreenTitle,
    headlineSmall = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.3).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 17.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    ),
    titleSmall = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 14.5.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
    ),
    bodyLarge = TesseraTypographyTokens.ChatResponse,
    bodyMedium = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 14.5.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    ),
    labelMedium = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.15.sp,
    ),
)
