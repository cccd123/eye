package com.museumglasses.guide.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ───────── 色彩：暖白、米白、墨黑、低饱和古铜。不使用渐变与发光。 ─────────
object Palette {
    val WarmWhite = Color(0xFFF7F4EE)   // 页面底色
    val Paper = Color(0xFFEFE9DF)       // 分区、卡片底
    val PaperDeep = Color(0xFFE6DED1)   // 按下、占位图
    val Ink = Color(0xFF1F1D1A)         // 正文、标题
    val InkSoft = Color(0xFF5C574F)     // 次要文字
    val InkFaint = Color(0xFF8F887D)    // 辅助说明
    val Line = Color(0xFFDCD3C5)        // 细分隔线
    val Bronze = Color(0xFF8C6B45)      // 唯一强调色
    val BronzeDeep = Color(0xFF6E5233)
    val Error = Color(0xFF9A3B2E)
    val Ok = Color(0xFF4F6B4A)
}

private val Colors = lightColorScheme(
    primary = Palette.Bronze,
    onPrimary = Palette.WarmWhite,
    primaryContainer = Palette.Paper,
    onPrimaryContainer = Palette.Ink,
    secondary = Palette.InkSoft,
    onSecondary = Palette.WarmWhite,
    background = Palette.WarmWhite,
    onBackground = Palette.Ink,
    surface = Palette.WarmWhite,
    onSurface = Palette.Ink,
    surfaceVariant = Palette.Paper,
    onSurfaceVariant = Palette.InkSoft,
    surfaceContainer = Palette.Paper,
    surfaceContainerHigh = Palette.Paper,
    surfaceContainerHighest = Palette.PaperDeep,
    surfaceContainerLow = Palette.WarmWhite,
    surfaceContainerLowest = Palette.WarmWhite,
    outline = Palette.Line,
    outlineVariant = Palette.Line,
    error = Palette.Error,
    onError = Palette.WarmWhite,
)

/*
 * 字体兼容策略：
 *  - 不打包任何字体文件，也不使用 Google 可下载字体（华为等无 GMS 的设备不可用）。
 *  - 标题用 FontFamily.Serif：有中文衬线字体的设备（多数原生 Android 带 Noto Serif CJK）显示宋体风格，
 *    没有的设备（如部分华为 / 鸿蒙机型）自动回落到系统中文字体，不会出现方块字。
 *  - 只用 Normal / Medium 两档字重：很多系统中文字体没有 Light/Thin，强行使用会被替换或发虚。
 *  - 中文不加字距；行高按 1.5~1.75 倍设置，避免多行汉字挤在一起；全部使用 sp，跟随系统字号缩放。
 */
private val Serif = FontFamily.Serif
private val Sans = FontFamily.Default

private val GuideTypography = Typography(
    displaySmall = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Normal, fontSize = 32.sp, lineHeight = 42.sp),
    headlineMedium = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Normal, fontSize = 28.sp, lineHeight = 38.sp),
    headlineSmall = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Normal, fontSize = 22.sp, lineHeight = 32.sp),
    titleLarge = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Normal, fontSize = 20.sp, lineHeight = 30.sp),
    titleMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp),
    titleSmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 17.sp, lineHeight = 30.sp),
    bodyMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 24.sp),
    bodySmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 20.sp),
    labelLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp),
    labelMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
)

private val GuideShapes = Shapes(
    extraSmall = RoundedCornerShape(2.dp),
    small = RoundedCornerShape(2.dp),
    medium = RoundedCornerShape(4.dp),
    large = RoundedCornerShape(4.dp),
    extraLarge = RoundedCornerShape(6.dp),
)

@Composable
fun GuideTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, typography = GuideTypography, shapes = GuideShapes, content = content)
}
