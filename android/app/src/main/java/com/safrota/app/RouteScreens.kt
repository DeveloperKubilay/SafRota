package com.safrota.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/** Bugün değilse "yarın " ya da "24 Ara ". */
private fun dayName(iso: String): String {
    val d = runCatching { Instant.parse(iso).atZone(ZONE).toLocalDate() }.getOrNull() ?: return ""
    val n = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(ZONE), d)
    return if (n == 0L) "" else if (n == 1L) "Yarın " else d.format(DAY) + " "
}
private val DAY = java.time.format.DateTimeFormatter.ofPattern("d MMM", TR)

fun spot(name: String, fallback: String) = if (name == "START" || name == "END" || name.isBlank()) fallback else name

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlanScreen(s: UiState, vm: AppViewModel, locationNeed: String?, askLocation: () -> Unit) {
    var picking by remember { mutableStateOf<Boolean?>(null) } // true: varış saati
    Column(Modifier.page().statusBarsPadding()) {
        Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ vm.back() }) { Glyph(R.drawable.ic_arrow_back, "Geri") }
            Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(sr.sunken)) {
                PlanField(s.from?.name ?: "Bulunduğun yer", "Nereden") { vm.push(Screen.Search(Target.FROM)) }
                HorizontalDivider(Modifier.padding(start = 14.dp), color = sr.line)
                PlanField(s.to?.name ?: "Varış yeri seç", "Nereye") { vm.push(Screen.Search(Target.TO)) }
            }
            IconButton(vm::swap) { Glyph(R.drawable.ic_swap_vert, "Yönü değiştir") }
        }
        FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val set = s.time?.let { dayName(it).lowercase(TR) + clock(it) }
            Choice("Şimdi", s.time == null) { if (s.time != null) vm.setTime(null, false) }
            Choice(if (set != null && !s.arriveBy) "Çıkış $set" else "Çıkış saati", set != null && !s.arriveBy) { picking = false }
            Choice(if (set != null && s.arriveBy) "Varış $set" else "Varış saati", set != null && s.arriveBy) { picking = true }
            Choice("Az yürü", s.lessWalk) { vm.setLessWalk(!s.lessWalk) }
        }
        val p = s.plan
        LazyColumn(Modifier.fillMaxSize(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            when {
                s.from == null && s.me == null -> item {
                    Column(Modifier.padding(20.dp)) {
                        Text("Başlangıç konumu belirlenemedi.", style = MaterialTheme.typography.titleMedium)
                        Text(if (locationNeed != null) "Konumunu aç ya da başlangıç yerini seç." else "Konumun bekleniyor. İstersen başlangıç yerini kendin seç.", Modifier.padding(top = 4.dp, bottom = 14.dp), color = sr.muted)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (locationNeed != null) Choice("Konumu aç", true, onClick = askLocation)
                            Choice("Yer seç", locationNeed == null) { vm.push(Screen.Search(Target.FROM)) }
                        }
                    }
                }
                s.planError != null -> item { Failure(s.planError, vm::plan) }
                s.to == null -> item { Note("Nereye gideceğini seç.") }
                p == null -> item { Busy() }
                p.routes.isEmpty() && p.walk == null && s.city != null && s.city.id != "tcdd" && "bus" !in s.city.modes -> item {
                    Column(Modifier.padding(20.dp)) {
                        Text("Raylı hatlarla gidilemiyor.", style = MaterialTheme.typography.titleMedium)
                        Text("${s.city.name} belediyesi otobüs verisi yayımlamıyor; burada yalnız raylı hatları arayabiliyoruz. Otobüsle bir yol olabilir.", Modifier.padding(top = 4.dp), color = sr.muted)
                    }
                }
                p.routes.isEmpty() && p.walk == null -> item {
                    Column(Modifier.padding(20.dp)) {
                        Text("Bu saatte toplu taşıma bulunamadı.", style = MaterialTheme.typography.titleMedium)
                        Text("Gece saatlerinde veya durağa uzak yerlerde seçenek olmayabilir. Çıkış saatini değiştirip dene.", Modifier.padding(top = 4.dp), color = sr.muted)
                    }
                }
                else -> {
                    val wait = p.routes.minOfOrNull { epoch(it.start) ?: Long.MAX_VALUE }?.let { (it - System.currentTimeMillis()) / 60_000 } ?: 0
                    if (s.time == null && wait >= 40) item { Note("Şu an sefer yok. İlk seçenek ${clock(p.routes.minBy { it.start }.start)}, yani ${duration((wait * 60).toInt())} sonra.") }
                    if (p.walk != null && p.walkFirst) item { WalkCard(p.walk) { vm.openRoute(p.walk) } }
                    items(p.routes) { r -> RouteCard(r) { vm.openRoute(r) } }
                    if (p.walk != null && !p.walkFirst) item { WalkCard(p.walk) { vm.openRoute(p.walk) } }
                    s.old?.let { if (p.routes.isNotEmpty()) item { Note(it) } }
                    if (p.routes.any { it.approx }) item { Note("~ işaretli süreler yaklaşıktır: bu hatların kalkış saatleri değil, yalnız kaç dakikada bir geldiği yayımlanıyor.", Modifier.padding(top = 4.dp)) }
                }
            }
        }
    }
    picking?.let { arrive -> TimeDialog(arrive, { picking = null }) { iso -> picking = null; vm.setTime(iso, arrive) } }
}

@Composable
private fun PlanField(text: String, label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Değiştir", onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.widthIn(min = 66.dp).padding(end = 8.dp), softWrap = false, color = sr.muted, style = MaterialTheme.typography.bodySmall)
        Text(text, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RouteCard(r: Route, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            BigValue((if (r.approx) "~" else "") + duration(r.seconds))
            Text("${clock(r.start)} – ${clock(r.end)}", Modifier.weight(1f).padding(start = 12.dp, bottom = 3.dp), fontFamily = Narrow, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            if (r.why.isNotEmpty()) Text(r.why.first(), Modifier.padding(bottom = 3.dp), color = sr.cobalt, style = MaterialTheme.typography.labelLarge)
        }
        RouteStrip(r, Modifier.padding(vertical = 9.dp))
        RouteSteps(r)
        val first = r.legs.firstOrNull { it.isRide }
        Text(
            listOfNotNull(
                first?.let { "${clock(it.from.time)} ${stopFrom(it.from.name)}" }, if (r.transfers == 0) "aktarmasız" else "${r.transfers} aktarma",
                "${distance(r.walkMeters.toDouble())} yürüme",
            ).joinToString(", "), Modifier.padding(top = 8.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall,
        )
        if (r.next.isNotEmpty()) Text("Daha sonra yola çıkmak istersen ${r.next.joinToString(", ") { clock(it) }}", Modifier.padding(top = 2.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = sr.line)
}

@Composable
private fun WalkCard(r: Route, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.drawable.ic_directions_walk, null, tint = sr.muted)
        Text("Yürüyerek", Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.titleSmall)
        Text("${duration(r.seconds)}, ${distance(r.walkMeters.toDouble())}", fontFamily = Narrow, fontWeight = FontWeight.Bold, fontSize = 19.sp)
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = sr.line)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(arrive: Boolean, onClose: () -> Unit, onPick: (String) -> Unit) {
    val now = remember { LocalTime.now(ZONE).let { if (arrive && it.hour < 23) it.plusHours(1) else it } }
    val t = rememberTimePickerState(now.hour, now.minute, true)
    var day by remember { mutableIntStateOf(0) }
    val today = remember { LocalDate.now(ZONE) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (arrive) "Kaçta varmak istiyorsun?" else "Kaçta çıkacaksın?", style = MaterialTheme.typography.titleLarge) },
        confirmButton = { TextButton({
            // Bugün için geçmiş bir saat seçildiyse ertesi gün kastedilmiştir.
            val at = today.plusDays(day.toLong()).atTime(t.hour, t.minute).atZone(ZONE).toInstant()
            onPick((if (at.isBefore(Instant.now().minusSeconds(300))) at.plusSeconds(86_400) else at).toString())
         }) { Text("Tamam") } },
        dismissButton = { TextButton(onClose) { Text("Vazgeç") } },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.padding(bottom = 16.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (i in 0..6) Choice(if (i == 0) "Bugün" else if (i == 1) "Yarın" else today.plusDays(i.toLong()).format(DAY), day == i) { day = i }
                }
                TimeInput(t)
            }
        },
    )
}

@Composable
fun RouteSheet(s: UiState, vm: AppViewModel, journey: ActiveJourney?, onStart: () -> Unit, onStop: () -> Unit, onRemind: () -> Unit) {
    val context = LocalContext.current
    val r = s.route ?: journey?.route ?: return
    val following = journey?.route?.like(r) == true
    var replace by remember(r) { mutableStateOf(false) }
    var sure by remember(r, following) { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    BigValue((if (r.approx) "~" else "") + duration(r.seconds), 34)
                    Text("${dayName(r.start)}${clock(r.start)} çıkış, ${clock(r.end)} varış", color = sr.muted)
                }
                IconButton({ vm.goHome() }) { Glyph(R.drawable.ic_close, "Kapat", tint = sr.muted) }
            }
        }
        item { RouteStrip(r, Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) }
        if (following) item { JourneyCard(journey!!, vm, onNext = JourneyService::next) {} }
        // Yarınki yola şimdiden "başla" demek anlamsız: önce hatırlatma önerilir.
        val early = (epoch(r.start) ?: 0) - System.currentTimeMillis() > 25 * 60_000L
        if (early && !following) item {
            val set = s.reminded == r.start
            Choice(if (set) "Hatırlatma kuruldu, kaldırmak için dokun" else "Çıkış vakti hatırlat", !set, Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 54.dp), if (set) R.drawable.ic_check else R.drawable.ic_schedule) { if (set) vm.cancelReminder() else onRemind() }
            Spacer(Modifier.height(8.dp))
        }
        item {
            Choice(if (following) (if (journey!!.state.done) "Kapat" else if (sure) "Bitirmek için tekrar dokun" else "Yolculuğu bitir") else if (replace) "Eskisini bitir, bunu başlat" else if (early) "Yolculuğu şimdiden başlat" else "Yolculuğu başlat", !following && !early, Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 54.dp), if (following) null else R.drawable.ic_navigation) { if (following) { if (journey!!.state.done) { onStop(); vm.goHome() } else if (sure) onStop() else sure = true } else if (journey != null && !journey.state.done && !replace) replace = true else { replace = false; onStart() } }
        }
        if (replace && !following) item { Note("Şu an başka bir yolculuğu takip ediyorsun.") }
        else if (!following && r.legs.any { it.isRide }) item { Note("İneceğin durağa yaklaşınca haber veririz, ekran kapalıyken bile." + (if (s.city?.live == true && r.legs.any { it.mode == "bus" }) " Binmeni beklerken otobüsün yaklaşınca da haber veririz." else "") + if (s.saved.voice) (if (s.saved.voiceHeadphonesOnly) " Kulaklık takılıysa sesli söyleriz." else " Sesli de söyleriz.") else "") }
        if (!following) item {
            Choice("Paylaş", false, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth(), R.drawable.ic_share) { share(context, r, s.to?.name) }
        } else item { Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Choice("Yolculuğunu paylaş", false, Modifier.fillMaxWidth(), R.drawable.ic_share) { share(context, r, s.to?.name) } } }
        item { Spacer(Modifier.height(8.dp)) }
        val activeLeg = if (following && !journey!!.state.done) journey.state.leg else -1
        val firstRideIdx = r.legs.indexOfFirst { it.isRide }
        r.legs.forEachIndexed { i, l ->
            item(key = "leg$i") {
                if (l.isRide) {
                    val isCurrentWait = activeLeg == i && !journey!!.state.riding
                    val isNextRide = following && activeLeg in 0 until i && r.legs.subList(activeLeg, i).none { it.isRide }
                    val isFirstPreview = !following && firstRideIdx == i
                    RideBlock(
                        r, i, vm,
                        reach = { if (isCurrentWait) null else reach(r, i) },
                        isCurrentWait = isCurrentWait,
                        autoFetch = isCurrentWait || isNextRide || isFirstPreview,
                        showWalkHint = (isFirstPreview || isNextRide) && !isCurrentWait,
                    )
                } else WalkBlock(l, i == 0, i == r.legs.lastIndex, s, r.legs.getOrNull(i + 1)?.from?.name)
            }
        }
    }
}

/** "16D ile geliyorum, 14:35 gibi oradayım": Android'in kendi paylaşma menüsü açılır, sunucuya bir şey gitmez. */
private fun share(context: android.content.Context, r: Route, to: String?) {
    val text = shareText(r, to)
    context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text), "Yolculuğunu paylaş"))
}

fun shareText(r: Route, to: String?): String {
    val lines = r.legs.filter { it.isRide }.joinToString(", sonra ") { it.line }
    val place = spot(r.legs.last().to.name, to?.takeIf { it != "Bulunduğun yer" } ?: "varış yeri")
    return "${dayName(r.start)}${clock(r.start)} çıkış, " + (if (lines.isEmpty()) "yürüyerek" else lines) + ". ${if (r.approx) "Yaklaşık " else ""}${clock(r.end)} varış: $place."
}

@Composable
private fun WalkBlock(l: Leg, first: Boolean, last: Boolean, s: UiState, stop: String?) {
    val dots = sr.muted
    if (first) Text(spot(l.from.name, s.from?.name ?: "Bulunduğun yer"), Modifier.padding(start = 56.dp, end = 20.dp, top = 8.dp), style = MaterialTheme.typography.titleSmall)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 48.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(24.dp).fillMaxHeight()) {
            drawLine(dots, Offset(size.width / 2, 6f), Offset(size.width / 2, size.height - 6f), 4.dp.toPx(), StrokeCap.Round, PathEffect.dashPathEffect(floatArrayOf(0.1f, 9.dp.toPx())))
        }
        Text(
            when {
                l.meters < 40 && last -> "Hedefin hemen yanında"
                l.meters < 40 && first -> "Zaten duraktasın"
                l.meters < 40 -> "Aynı yerde aktarma, ${duration(l.seconds)}"
                else -> (if (stop != null) "${stopTo(stop)} " else "") + "${duration(l.seconds)} yürü (${distance(l.meters.toDouble())})"
            },
            Modifier.padding(start = 12.dp),
            color = sr.muted,
        )
    }
    if (last) Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.drawable.ic_place, null, tint = sr.coral)
        Text(spot(l.to.name, s.to?.name ?: "Varış"), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.titleSmall)
    }
}

/** Bu araca en erken ne zaman binilebilir: öncekinden inince ya da durağa yürüyünce. Hemen binilebilecekse null. */
private fun reach(r: Route, i: Int): String? {
    if (r.legs.take(i).any { it.isRide }) return r.legs[i - 1].to.time ?: r.legs[i].from.time
    val start = epoch(r.legs[i].from.time) ?: return null
    val now = System.currentTimeMillis()
    val walk = r.legs.take(i).sumOf { it.seconds } * 1000L
    return if (start - now > 45 * 60_000L) Instant.ofEpochMilli(start - 60_000L).toString() else if (walk > 180_000) Instant.ofEpochMilli(now + walk - 60_000).toString() else null
}

@Composable
private fun rememberArrivals(l: Leg, since: String?, active: Boolean, vm: AppViewModel): Pair<Arrivals?, Boolean> {
    var got by remember(l, since) { mutableStateOf<Arrivals?>(null) }
    var failed by remember(l, since) { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(l, since, active) {
        if (!active) return@LaunchedEffect
        if (l.lineId != null && l.from.id != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try { got = vm.arrivals(l, since) { if (got == null) got = it }; failed = false } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true }
                delay(30_000)
            }
        } else failed = true
    }
    return got to failed
}

/** Durağa gelecek araçlar: rotadaki hat ve yerine binilebilecekler, 30 saniyede bir yenilenir. */
@Composable
fun ArrivalList(l: Leg, since: String?, vm: AppViewModel, modifier: Modifier = Modifier) {
    val (got, failed) = rememberArrivals(l, since, true, vm)
    ArrivalListContent(l, got, failed, vm, modifier)
}

@Composable
internal fun ArrivalListContent(l: Leg, got: Arrivals?, failed: Boolean, vm: AppViewModel, modifier: Modifier = Modifier) {
    Column(modifier) {
        // Aynı hattın kalkışları tek satırda: ilki büyük, sonrakiler altında.
        val rows = got?.rows.orEmpty().groupBy { it.line }.values.map { g -> g.first() to g.drop(1).filter { it.minutes != null && it.at != g.first().at } }
        when {
            rows.isNotEmpty() -> rows.take(5).forEach { (r, later) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).then(r.lineId?.let { id -> Modifier.clickable(onClickLabel = "Hattı aç") { vm.push(Screen.Line(id, l.from.id, r.head)) } } ?: Modifier).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    LinePlate(r.line, r.mode, r.color, lineId = r.lineId)
                    Text(if (later.isEmpty()) "" else "Sonra " + later.take(2).joinToString(", ") { x -> x.minutes?.takeIf { it < 60 }?.let { "$it dk" } ?: clock(x.at) }, Modifier.weight(1f).padding(horizontal = 10.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    Departure(r)
                }
            }
            failed -> Text("Geliş saatleri alınamadı. Planlanan: ${clock(l.from.time)}", color = sr.muted, style = MaterialTheme.typography.bodyMedium)
            got == null -> Text("Geliş saatlerine bakılıyor", color = sr.muted, style = MaterialTheme.typography.bodyMedium)
            else -> Text("Yakında geçecek araç görünmüyor. Planlanan: ${clock(l.from.time)}", color = sr.muted, style = MaterialTheme.typography.bodyMedium)
        }
        if (got?.live == "failed" && rows.isNotEmpty()) Text("Canlı konum şu an alınamıyor, planlanan saatler gösteriliyor.", Modifier.padding(top = 4.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RideBlock(route: Route, index: Int, vm: AppViewModel, reach: () -> String?, isCurrentWait: Boolean, autoFetch: Boolean, showWalkHint: Boolean) {
    val l = route.legs[index]
    var open by remember { mutableStateOf(false) }
    var arrivals by remember { mutableStateOf(false) }
    val since = remember(l, isCurrentWait) { reach() } // yürürken ve beklerken doğru pencereyi kullan
    val (got, failed) = rememberArrivals(l, since, autoFetch || arrivals, vm)
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(30_000)
            }
        }
    }
    val nextRow = got?.rows?.firstOrNull()
    val etaText = if (nextRow != null) {
        val m = nextRow.minutes
        when {
            m == null -> if ((nextRow.stopsAway ?: 0) <= 0) "Geliyor" else "${nextRow.stopsAway} durak"
            nextRow.source == "live" && m < 1 -> "Geliyor"
            m < 1 -> "Şimdi"
            m < 60 -> if (nextRow.source == "approx") "~$m dk" else "$m dk"
            else -> clock(nextRow.at)
        }
    } else {
        val rawMins = epoch(l.from.time)?.let { (it - nowMs) / 60_000L }
        when {
            rawMins == null -> clock(l.from.time)
            rawMins < -2 -> clock(l.from.time)
            rawMins < 1 -> "Şimdi"
            rawMins < 60 -> "$rawMins dk"
            else -> clock(l.from.time)
        }
    }
    val colorHex = legHex(route, index)
    val c = hex(colorHex)
    Column {
        StripStop(l.from.name, c, first = true, last = false, note = clock(l.from.time))
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Bar(c)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Durağa geliş saatleri") { arrivals = !arrivals }, verticalAlignment = Alignment.CenterVertically) {
                    RidePlates(l, tintHex = colorHex)
                    Text(if (l.head.isBlank() || l.alts.isNotEmpty() && !metrobus(l.lineId)) l.modeText() else "${l.head} yönü", Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (nextRow?.source == "live") {
                            LiveMark(sr.cobalt)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(etaText, color = sr.cobalt, style = MaterialTheme.typography.labelLarge)
                        Glyph(R.drawable.ic_expand_more, null, Modifier.size(18.dp).rotate(if (arrivals) 180f else 0f), sr.cobalt)
                    }
                }
                if (l.alts.isNotEmpty() && !metrobus(l.lineId)) Text("Hangisi önce gelirse binebilirsin.", Modifier.padding(top = 4.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
                if (arrivals && showWalkHint && since != null) Text("Durağa vardığında gelecek araçlar", Modifier.padding(top = 6.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
                if (arrivals) ArrivalListContent(l, got, failed, vm, Modifier.padding(top = 6.dp))
                val n = l.stops.size + 1
                Text("$n durak, ${if (l.approx) "yaklaşık " else ""}${duration(l.seconds)}" + if (l.stops.isEmpty()) "" else if (open) "  gizle" else "  durakları göster",
                    Modifier.clip(RoundedCornerShape(8.dp)).then(if (l.stops.isEmpty()) Modifier else Modifier.clickable { open = !open }).heightIn(min = 48.dp).padding(top = 12.dp), color = if (l.stops.isEmpty()) sr.muted else sr.cobalt, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (open) l.stops.forEach { StripStop(it.name, c, first = false, last = false, note = clock(it.time)) }
        StripStop(l.to.name, c, first = false, last = true, note = clock(l.to.time))
    }
}

@Composable
private fun Bar(c: Color) = Canvas(Modifier.width(24.dp).fillMaxHeight()) { drawLine(c, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 9.dp.toPx()) }
