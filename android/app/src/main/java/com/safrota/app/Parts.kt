package com.safrota.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Glyph(id: Int, label: String?, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) =
    Icon(painterResource(id), label, modifier.size(24.dp), tint)

/** Vapur ve trenlerin numarası yoktur, adları tabelaya sığmaz: tabelada türü yazar, adı yanında durur. */
fun plateText(short: String, mode: String) = when {
    short.isBlank() -> modeName(mode)
    short.length <= 9 || mode == "bus" -> short
    "YHT" in short -> "YHT"
    mode == "train" -> "Tren"
    else -> modeName(mode)
}

/** Hat tabelası. Otobüste araç alnındaki köşeli levha, raylı ve deniz hatlarında yuvarlak işaret. */
@Composable
fun LinePlate(short: String, mode: String, color: String = "", modifier: Modifier = Modifier, large: Boolean = false, lineId: String? = null) {
    val c = hex(lineHex(color, mode, lineId))
    val shape = if (mode == "bus") RoundedCornerShape(if (large) 7.dp else 5.dp) else CircleShape
    val rim = if (sr.dark) Modifier.border(1.dp, Color.White.copy(alpha = 0.22f), shape) else Modifier
    Box(
        modifier.widthIn(min = if (large) 56.dp else 42.dp, max = 132.dp).background(c, shape).then(rim).padding(horizontal = if (large) 11.dp else 8.dp, vertical = if (large) 5.dp else 3.dp)
            .semantics(mergeDescendants = true) { contentDescription = "${modeName(mode)} $short" },
        contentAlignment = Alignment.Center,
    ) { Text(plateText(short, mode), color = onColor(c), fontFamily = Narrow, fontWeight = FontWeight.ExtraBold, fontSize = if (large) 24.sp else 18.sp, lineHeight = if (large) 28.sp else 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** Canlı veri işareti: yayın dalgası. */
@Composable
fun LiveMark(color: Color, modifier: Modifier = Modifier) = Canvas(modifier.size(11.dp)) {
    val s = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round)
    val o = Offset(1.5.dp.toPx(), size.height - 1.5.dp.toPx())
    drawCircle(color, 1.6.dp.toPx(), o)
    for (r in listOf(5.dp.toPx(), 8.5.dp.toPx())) drawArc(color, -90f, 90f, false, Offset(o.x - r, o.y - r), Size(r * 2, r * 2), style = s)
}

/** Kalkışın ne zaman olduğu ve bunu nereden bildiğimiz. Canlı: dakika. Tarife: saat. Yaklaşık: sıklıktan. */
@Composable
fun Departure(row: BoardRow, modifier: Modifier = Modifier) {
    val live = row.source == "live"
    val m = row.minutes
    val main = when {
        m == null -> if ((row.stopsAway ?: 0) <= 0) "Geliyor" else "${row.stopsAway} durak"
        live && m < 1 -> "Geliyor"
        m < 1 -> "Şimdi"
        m < 60 && row.source != "schedule" -> if (live) "$m dk" else "~$m dk"
        m < 60 -> "$m dk"
        else -> clock(row.at)
    }
    val note = when (row.source) {
        "live" -> if (m != null && row.stopsAway != null && row.stopsAway > 0) "${row.stopsAway} durak uzakta" else "canlı"
        "old" -> "eski konum"
        "approx" -> "yaklaşık"
        else -> if (m != null && m < 60) "planlanan ${clock(row.at)}" else "planlanan"
    }
    val tint = if (live) sr.live else sr.ink
    Column(modifier, horizontalAlignment = Alignment.End) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (live) LiveMark(tint, Modifier.padding(end = 1.dp))
            if (live) Spacer(Modifier.width(4.dp))
            Text(main, color = tint, fontFamily = Narrow, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 23.sp, maxLines = 1)
        }
        Text(note, color = if (live) sr.live else sr.muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

/** Aynı hattın aynı yöne giden kalkışları tek satırda toplanır: ilki büyük, sonrakiler altında. */
fun merged(rows: List<BoardRow>): List<Pair<BoardRow, List<BoardRow>>> =
    rows.groupBy { Triple(it.lineId ?: it.line, it.line, it.head) }.values.map { g -> g.first() to g.drop(1).filter { it.minutes != null } }

@Composable
fun DepartureRow(row: BoardRow, later: List<BoardRow> = emptyList(), onClick: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 20.dp, vertical = 8.dp).heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LinePlate(row.line, row.mode, row.color, lineId = row.lineId)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(row.head, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (later.isNotEmpty()) Text("Sonra " + later.take(3).joinToString(", ") { r -> r.minutes?.takeIf { it < 60 }?.let { "$it dk" } ?: clock(r.at) }, color = sr.muted, style = MaterialTheme.typography.bodySmall)
        }
        Departure(row)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 6.dp), style = MaterialTheme.typography.titleSmall, color = sr.muted)

@Composable
fun Note(text: String, modifier: Modifier = Modifier) = Text(text, modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = sr.muted, style = MaterialTheme.typography.bodyMedium)

@Composable
fun RoundButton(icon: Int, label: String, modifier: Modifier = Modifier, tint: Color = sr.ink, onClick: () -> Unit) {
    Surface(onClick, modifier.size(48.dp), shape = CircleShape, color = sr.surface, shadowElevation = 3.dp, border = if (sr.dark) BorderStroke(1.dp, sr.line) else null) { Box(contentAlignment = Alignment.Center) { Glyph(icon, label, tint = tint) } }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun Choice(text: String, selected: Boolean, modifier: Modifier = Modifier, icon: Int? = null, iconLabel: String? = null, onHold: (() -> Unit)? = null, holdLabel: String = "Değiştir", onClick: () -> Unit) {
    val bg = if (selected) sr.cobalt else sr.sunken
    val fg = if (selected) sr.onCobalt else sr.ink
    Row(modifier.clip(RoundedCornerShape(12.dp)).background(bg).combinedClickable(onLongClickLabel = if (onHold != null) holdLabel else null, onLongClick = onHold, onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon != null) { Glyph(icon, iconLabel, Modifier.size(20.dp), fg); Spacer(Modifier.width(8.dp)) }
        Text(text, color = fg, style = MaterialTheme.typography.labelLarge, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center, overflow = TextOverflow.Ellipsis)
    }
}

/** Yolculuğun süresiyle orantılı şerit: her hat kendi renginde, yürüyüşler soluk. */
@Composable
fun RouteStrip(route: Route, modifier: Modifier = Modifier) {
    val walk = sr.line
    Canvas(modifier.fillMaxWidth().height(8.dp)) {
        val gap = 3.dp.toPx()
        val total = route.legs.sumOf { maxOf(it.seconds, 45) }.toFloat()
        var x = 0f
        route.legs.forEachIndexed { i, l ->
            val w = size.width * maxOf(l.seconds, 45) / total
            val h = size.height / 2
            val c = if (l.isRide) hex(legHex(route, i)) else walk
            val a = x + h; val b = maxOf(a + 0.1f, x + w - h - gap)
            drawLine(c, Offset(a, h), Offset(b, h), if (l.isRide) size.height else size.height / 2, StrokeCap.Round)
            x += w
        }
    }
}

/** Binilecek hat ve yerine binilebilecekler: 19F / 16 +2. */
@Composable
fun RidePlates(l: Leg, modifier: Modifier = Modifier, tintHex: String? = null) {
    val tintBus = tintHex != null && !metrobus(l.lineId) && l.mode == "bus"
    val plateColor = if (tintBus) tintHex!! else l.color
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        LinePlate(if (metrobus(l.lineId)) "Metrobüs" else l.line, l.mode, plateColor, lineId = l.lineId)
        if (metrobus(l.lineId)) return@Row
        l.alts.take(2).forEach {
            val altColor = if (tintBus && it.mode == "bus" && !metrobus(it.id)) tintHex!! else it.color
            LinePlate(it.short, it.mode, altColor, lineId = it.id)
        }
        if (l.alts.size > 2) Text("+${l.alts.size - 2}", Modifier.semantics { contentDescription = "ve ${l.alts.size - 2} hat daha" }, color = sr.muted, fontFamily = Narrow, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouteSteps(route: Route, modifier: Modifier = Modifier) {
    val steps = route.legs.mapIndexedNotNull { idx, l -> if (l.isRide || l.seconds >= 90) idx to l else null }
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEachIndexed { pos, (idx, l) ->
            if (pos > 0) Box(Modifier.heightIn(min = 24.dp), contentAlignment = Alignment.Center) {
                Glyph(R.drawable.ic_chevron_right, null, Modifier.size(16.dp), sr.muted)
            }
            if (l.isRide) RidePlates(l, tintHex = legHex(route, idx))
            else Row(Modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.ic_directions_walk, "Yürü", Modifier.size(18.dp), sr.muted)
                Text("${maxOf(1, l.seconds / 60)} dk", color = sr.muted, fontFamily = Narrow, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            }
        }
    }
}

/** "38 dk" gibi değerlerde sayıyı öne çıkarır. */
@Composable
fun BigValue(text: String, size: Int = 30) {
    Text(buildAnnotatedString {
        text.split(' ').forEachIndexed { i, w ->
            if (i > 0) append(' ')
            if (w.any { it.isDigit() }) append(w) else withStyle(SpanStyle(fontSize = (size * 0.6f).sp, fontWeight = FontWeight.SemiBold)) { append(w) }
        }
    }, fontFamily = Narrow, fontWeight = FontWeight.ExtraBold, fontSize = size.sp, lineHeight = (size + 4).sp, color = sr.ink)
}
