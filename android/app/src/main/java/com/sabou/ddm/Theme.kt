package com.sabou.ddm

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sabou.ddm.engine.Download

/**
 * Download Desk Manager V3 look: dark-slate default matching the PC version,
 * crisp 1dp borders, cobalt-to-sky progress bars, glossy squircle badges,
 * and optional light/system modes plus 6 accent palettes.
 */
object Ui {
    /** 0: like the phone, 1: light, 2: dark slate (default, matches PC v3). */
    var mode by mutableIntStateOf(2)
        private set

    /** The phone is in its dark look (MainActivity updates this). */
    var systemDark by mutableStateOf(true)

    var accent by mutableIntStateOf(0)
        private set

    private var prefs: SharedPreferences? = null

    val dark: Boolean get() = mode == 2 || (mode == 0 && systemDark)

    /** The 6 PC-inspired accent gradients: (start, end). */
    val ACCENTS = listOf(
        0xFF2563EB to 0xFF38BDF8, // Cobalt -> Sky Blue (PC v3 default)
        0xFF1565C0 to 0xFF60A5FA, // Ocean Blue
        0xFF6D5DFC to 0xFFA78BFA, // Midnight Violet
        0xFF16A34A to 0xFF4ADE80, // Forest Emerald
        0xFFD4513A to 0xFFFBBF24, // Sunset Amber
        0xFF00A6FF to 0xFF00D1FF, // Cyber Neon
    )

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
        prefs = p
        mode = p.getInt("themeMode", 2).coerceIn(0, 2)
        accent = p.getInt("accent", 0).coerceIn(0, ACCENTS.size - 1)
    }

    fun pickMode(m: Int) {
        mode = m
        prefs?.edit()?.putInt("themeMode", m)?.apply()
    }

    fun pickAccent(a: Int) {
        accent = a
        prefs?.edit()?.putInt("accent", a)?.apply()
    }

    private fun c(light: Long, dark: Long) = Color(if (this.dark) dark else light)

    val Accent: Color get() = Color(ACCENTS[accent].first)
    val AccentEnd: Color get() = Color(ACCENTS[accent].second)

    // Semantic aliases so every screen stays consistent with the active accent
    val Violet: Color get() = Accent
    val Blue: Color get() = AccentEnd

    // Exact PC v3 Dark Slate (mode 1) & Clean Light Slate (mode 0) tokens
    val Ink: Color get() = c(0xFF0F172A, 0xFFEEF2F9)
    val Muted: Color get() = c(0xFF64748B, 0xFF8B96AB)
    val Label: Color get() = c(0xFF334155, 0xFFCBD5E1)
    val Page: Color get() = c(0xFFF1F5F9, 0xFF131720)
    val Card: Color get() = c(0xFFFFFFFF, 0xFF181D27)
    val TopBarBg: Color get() = c(0xFFFFFFFF, 0xFF1D2330)
    val Line: Color get() = c(0xFFE2E8F0, 0xFF293142)
    val Soft: Color get() = c(0xFFEEF2F7, 0xFF222938)
    val Chip: Color get() = c(0xFFE2E8F0, 0xFF232B3B)
    val Track: Color get() = c(0xFFE2E8F0, 0xFF11151F)
    val Field: Color get() = c(0xFFFFFFFF, 0xFF141923)
    val FieldLine: Color get() = c(0xFFCBD5E1, 0xFF293142)
    val Select: Color get() = c(0xFFDBEAFE, 0xFF1C3F6E)
    val SelectLine: Color get() = c(0xFF60A5FA, 0xFF3B82F6)
    val Red: Color get() = c(0xFFDC2626, 0xFFF87171)
    val Green: Color get() = c(0xFF16A34A, 0xFF4ADE80)
    val Warn: Color get() = c(0xFFD97706, 0xFFFBBF24)
    val ShieldBg: Color get() = c(0xFFDCFCE7, 0xFF132E24)
    val Handle: Color get() = c(0xFFCBD5E1, 0xFF364156)
    val Disabled: Color get() = c(0xFF94A3B8, 0xFF2B3548)

    val Gradient: Brush get() = Brush.linearGradient(listOf(Accent, AccentEnd))
    val Bar: Brush get() = Brush.horizontalGradient(listOf(Accent, AccentEnd))
    val OkBar: Brush get() = Brush.horizontalGradient(listOf(Color(0xFF16A34A), Color(0xFF4ADE80)))

    /** A soft surface tint that blends cleanly onto cards in dark mode. */
    fun tint(color: Color): Color = if (dark) color.copy(alpha = 0.16f).compositeOver(Card) else color.copy(alpha = 0.12f).compositeOver(Card)

    val Cairo = FontFamily(
        Font(R.font.cairo_400, FontWeight.Normal),
        Font(R.font.cairo_700, FontWeight.Bold),
        Font(R.font.cairo_800, FontWeight.ExtraBold),
    )
}

/**
 * Modern glossy squircle badge matching Download Desk Manager V3 on PC
 * (145deg gradient, crisp translucent rim, and soft top specular highlight).
 */
@Composable
fun SquircleBadge(
    topColor: Color,
    bottomColor: Color,
    size: Dp = 44.dp,
    radius: Dp = 13.dp,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(topColor, bottomColor),
                    start = Offset(0f, 0f),
                    end = Offset(100f, 120f),
                )
            )
            .border(0.8.dp, Color(0x38FFFFFF), shape),
    ) {
        // Subtle top glass gloss matching PC common.slint SquircleBadge
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 2.dp, start = 4.dp, end = 4.dp)
                .fillMaxWidth()
                .height(size * 0.30f)
                .clip(RoundedCornerShape(radius * 0.65f))
                .background(Brush.verticalGradient(listOf(Color(0x44FFFFFF), Color.Transparent))),
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            content()
        }
    }
}

/**
 * PC-matched file type badge (4K/MP4 red, MP3 green, ZIP amber, ISO/EXE blue,
 * APK emerald, PDF crimson, IMG teal, Torrent cyan-teal, General slate).
 */
@Composable
fun FileTypeBadge(d: Download, size: Dp = 44.dp) {
    val ext = d.name.substringAfterLast('.', "").lowercase()
    val (label, top, bot) = when {
        d.torrent || ext == "torrent" -> Triple("BT", Color(0xFF14B8A6), Color(0xFF0D9488))
        d.category == "Video" || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "ts", "m4v") -> {
            val tag = when {
                d.name.contains("2160", true) || d.name.contains("4k", true) -> "4K"
                ext in setOf("mp4", "mkv", "mov", "avi", "webm") -> ext.uppercase()
                else -> "MP4"
            }
            Triple(tag, Color(0xFFEF4444), Color(0xFFDC2626))
        }
        d.category == "Music" || ext in setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac") -> {
            val tag = if (ext in setOf("mp3", "m4a", "wav", "ogg", "aac")) ext.uppercase() else "MP3"
            Triple(tag, Color(0xFF22C55E), Color(0xFF16A34A))
        }
        d.category == "Compressed" || ext in setOf("zip", "rar", "7z", "tar", "gz", "xz") -> {
            val tag = if (ext in setOf("zip", "rar", "7z", "tar", "gz")) ext.uppercase() else "ZIP"
            Triple(tag, Color(0xFFF59E0B), Color(0xFFD97706))
        }
        ext == "apk" || ext == "xapk" -> Triple("APK", Color(0xFF22C55E), Color(0xFF15803D))
        ext == "iso" || ext == "img" -> Triple("ISO", Color(0xFF3B82F6), Color(0xFF1D4ED8))
        d.category == "Programs" || ext in setOf("exe", "msi", "dmg", "deb", "appimage") -> {
            val tag = if (ext in setOf("exe", "msi", "deb", "dmg")) ext.uppercase() else "APP"
            Triple(tag, Color(0xFF3B82F6), Color(0xFF1D4ED8))
        }
        ext == "pdf" -> Triple("PDF", Color(0xFFEF4444), Color(0xFFB91C1C))
        d.category == "Documents" || ext in setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub") -> {
            val tag = when (ext) {
                "doc", "docx" -> "DOC"
                "xls", "xlsx" -> "XLS"
                "ppt", "pptx" -> "PPT"
                "txt" -> "TXT"
                else -> "DOC"
            }
            val (t, b) = when (tag) {
                "XLS" -> Color(0xFF10B981) to Color(0xFF059669)
                "PPT" -> Color(0xFFFB923C) to Color(0xFFEA580C)
                "TXT" -> Color(0xFF94A3B8) to Color(0xFF475569)
                else -> Color(0xFF3B82F6) to Color(0xFF1D4ED8)
            }
            Triple(tag, t, b)
        }
        d.category == "Images" || ext in setOf("png", "jpg", "jpeg", "webp", "gif", "svg", "bmp") -> {
            val tag = if (ext in setOf("png", "jpg", "gif", "svg")) ext.uppercase() else "IMG"
            Triple(tag, Color(0xFF2DD4BF), Color(0xFF0D9488))
        }
        else -> {
            val tag = ext.takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) }?.uppercase() ?: "FILE"
            Triple(tag, Color(0xFF64748B), Color(0xFF475569))
        }
    }
    SquircleBadge(top, bot, size = size, radius = 13.dp) {
        Text(
            label,
            color = Color.White,
            fontWeight = FontWeight.ExtraBold,
            fontSize = if (label.length >= 4) 11.sp else 13.sp,
            letterSpacing = 0.3.sp,
            maxLines = 1,
        )
    }
}

@Composable
fun DdmTheme(content: @Composable () -> Unit) {
    val base = Typography()
    fun TextStyle.cairo() = copy(fontFamily = Ui.Cairo)
    val type = Typography(
        displayLarge = base.displayLarge.cairo(), displayMedium = base.displayMedium.cairo(),
        displaySmall = base.displaySmall.cairo(), headlineLarge = base.headlineLarge.cairo(),
        headlineMedium = base.headlineMedium.cairo(), headlineSmall = base.headlineSmall.cairo(),
        titleLarge = base.titleLarge.cairo(), titleMedium = base.titleMedium.cairo(),
        titleSmall = base.titleSmall.cairo(), bodyLarge = base.bodyLarge.cairo(),
        bodyMedium = base.bodyMedium.cairo(), bodySmall = base.bodySmall.cairo(),
        labelLarge = base.labelLarge.cairo(), labelMedium = base.labelMedium.cairo(),
        labelSmall = base.labelSmall.cairo(),
    )
    MaterialTheme(
        colorScheme = if (Ui.dark) darkColorScheme(
            primary = Ui.Accent, secondary = Ui.AccentEnd,
            background = Ui.Page, surface = Ui.Card,
            onSurface = Ui.Ink, onBackground = Ui.Ink,
            surfaceContainerHigh = Ui.Card, surfaceContainer = Ui.Card, surfaceContainerLow = Ui.Card,
            surfaceContainerHighest = Ui.Soft, onSurfaceVariant = Ui.Label, outline = Ui.Line,
        ) else lightColorScheme(
            primary = Ui.Accent, secondary = Ui.AccentEnd,
            background = Ui.Page, surface = Color.White,
            onSurface = Ui.Ink, onBackground = Ui.Ink,
            surfaceContainerHigh = Color.White, surfaceContainer = Color.White,
            onSurfaceVariant = Ui.Label, outline = Ui.Line,
        ),
        typography = type,
    ) {
        // Right-to-left in Arabic, regardless of system language
        CompositionLocalProvider(LocalLayoutDirection provides if (L.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, content = content)
    }
}
