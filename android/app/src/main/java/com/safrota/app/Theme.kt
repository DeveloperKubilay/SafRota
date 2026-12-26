package com.safrota.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** İznik çinisi: sır beyazı üstünde kobalt, turkuaz ve mercan. */
@Immutable
data class Palette(
    val dark: Boolean, val surface: Color, val sunken: Color, val ink: Color, val muted: Color, val line: Color,
    val cobalt: Color, val onCobalt: Color, val live: Color, val coral: Color, val coralSoft: Color,
)

private val Light = Palette(
    dark = false, surface = Color.White, sunken = Color(0xFFEEF2FA), ink = Color(0xFF111C3D), muted = Color(0xFF56627F), line = Color(0xFFDDE3EF),
    cobalt = Color(0xFF1C45C2), onCobalt = Color.White, live = Color(0xFF007A83), coral = Color(0xFFC8371F), coralSoft = Color(0xFFFDE9E4),
)
private val Dark = Palette(
    dark = true, surface = Color(0xFF111A30), sunken = Color(0xFF1C2744), ink = Color(0xFFEAF0FF), muted = Color(0xFF9FACCB), line = Color(0xFF2A3656),
    cobalt = Color(0xFF8AA8FF), onCobalt = Color(0xFF0B1636), live = Color(0xFF45D0D6), coral = Color(0xFFFF8B75), coralSoft = Color(0xFF3A2130),
)

private val LocalPalette = staticCompositionLocalOf { Light }
val sr: Palette @Composable get() = LocalPalette.current

@OptIn(ExperimentalTextApi::class)
private fun family(res: Int) = FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold).map {
    Font(res, it, variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)))
})
/** Sofya şehrinin tabelaları için çizilmiş yazı ailesi; dar kesimi hat tabelalarında ve saatlerde kullanılır. */
val Sans = family(R.font.sofia_sans)
val Narrow = family(R.font.sofia_condensed)

private fun t(size: Int, line: Int, w: FontWeight = FontWeight.Normal) = TextStyle(fontFamily = Sans, fontSize = size.sp, lineHeight = line.sp, fontWeight = w)
private val Type = Typography(
    headlineMedium = t(28, 32, FontWeight.ExtraBold), titleLarge = t(23, 27, FontWeight.Bold), titleMedium = t(18, 23, FontWeight.Bold), titleSmall = t(16, 21, FontWeight.SemiBold),
    bodyLarge = t(17, 23), bodyMedium = t(16, 21), bodySmall = t(14, 19), labelLarge = t(16, 20, FontWeight.SemiBold), labelMedium = t(14, 18, FontWeight.SemiBold), labelSmall = t(13, 16, FontWeight.Medium),
)

@Composable
fun SafRotaTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) Dark else Light
    val scheme = if (p.dark) darkColorScheme(primary = p.cobalt, onPrimary = p.onCobalt, surface = p.surface, onSurface = p.ink, onSurfaceVariant = p.muted, background = p.surface, onBackground = p.ink, surfaceContainerHigh = p.surface, surfaceContainerHighest = p.sunken, surfaceContainerLow = p.surface, outlineVariant = p.line, secondaryContainer = p.sunken, onSecondaryContainer = p.ink, primaryContainer = p.sunken, onPrimaryContainer = p.ink)
    else lightColorScheme(primary = p.cobalt, onPrimary = p.onCobalt, surface = p.surface, onSurface = p.ink, onSurfaceVariant = p.muted, background = p.surface, onBackground = p.ink, surfaceContainerHigh = p.surface, surfaceContainerHighest = p.sunken, surfaceContainerLow = p.surface, outlineVariant = p.line, secondaryContainer = p.sunken, onSecondaryContainer = p.ink, primaryContainer = p.sunken, onPrimaryContainer = p.ink)
    CompositionLocalProvider(LocalPalette provides p) { MaterialTheme(scheme, typography = Type, content = content) }
}

fun modeHex(mode: String) = when (mode) {
    "metro" -> "#C4262E"; "tram" -> "#0B7F86"; "train" -> "#5A45B0"; "ferry" -> "#0E6FA8"; "cable" -> "#9A4C86"; else -> "#1C45C2"
}
private val HEX = Regex("[0-9a-fA-F]{6}")
private val TRANSFER_COLORS = listOf("#1C45C2", "#0D9488", "#7C3AED", "#D97706", "#DC2626")
/** Hattın resmi rengi; metrobüs turuncu, yoksa veya okunmayacak kadar beyazsa türünün rengi. */
fun lineHex(color: String, mode: String, lineId: String? = null): String {
    if (metrobus(lineId)) return "#E67E00"
    val c = color.removePrefix("#")
    if (!HEX.matches(c) || c == "000000") return modeHex(mode)
    val rgb = listOf(0, 2, 4).map { c.substring(it, it + 2).toInt(16) }
    val gray = rgb.max() - rgb.min() < 30 // açık gri hat pasif sanılıyor
    return if (Color(0xFF000000 or c.toLong(16)).luminance() < (if (gray) 0.35f else 0.85f)) "#$c" else modeHex(mode)
}
/** Rota çizgisinde aynı renkte art arda gelen araçları birbirinden ayırır. */
fun legHex(route: Route, legIndex: Int): String {
    val used = HashSet<String>()
    var current = ""
    for (i in 0..legIndex) {
        val l = route.legs[i]
        if (!l.isRide) continue
        val base = lineHex(l.color, l.mode, l.lineId)
        val picked = if (base !in used) base else TRANSFER_COLORS.firstOrNull { it !in used } ?: base
        used += picked
        current = picked
    }
    return current.ifEmpty { lineHex(route.legs[legIndex].color, route.legs[legIndex].mode, route.legs[legIndex].lineId) }
}
fun hex(s: String) = Color(0xFF000000 or s.removePrefix("#").toLong(16))
fun onColor(c: Color) = if (c.luminance() > 0.42f) Color(0xFF111C3D) else Color.White
fun modeIcon(mode: String) = when (mode) {
    "metro" -> R.drawable.ic_directions_subway; "tram" -> R.drawable.ic_tram; "train" -> R.drawable.ic_train; "ferry" -> R.drawable.ic_directions_boat
    "cable" -> R.drawable.ic_cable; "walk" -> R.drawable.ic_directions_walk; else -> R.drawable.ic_directions_bus
}
fun modeName(mode: String) = when (mode) {
    "metro" -> "Metro"; "tram" -> "Tramvay"; "train" -> "Tren"; "ferry" -> "Vapur"; "cable" -> "Teleferik ve füniküler"; else -> "Otobüs"
}
