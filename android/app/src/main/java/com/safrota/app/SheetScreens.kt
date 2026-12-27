package com.safrota.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeSheet(s: UiState, vm: AppViewModel, locationNeed: String?, askLocation: () -> Unit, journey: ActiveJourney?) {
    var open by remember(s.city?.id) { mutableStateOf(emptySet<String>()) }
    var editing by remember(s.city?.id) { mutableStateOf(false) }
    val locationOff = locationNeed != null
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
        if (journey != null) item { JourneyCard(journey, vm) { vm.openRoute(journey.route) } }
        else if (s.aboard.isNotEmpty()) item { AboardCard(s.aboard, vm) }
        if (locationNeed != null) item { LocationCard(locationNeed, askLocation) }
        item {
            Row(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(sr.cobalt).clickable { vm.push(Screen.Search(Target.TO)) }.heightIn(min = 58.dp).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Nereye gidiyorsun?", Modifier.weight(1f), color = sr.onCobalt, style = MaterialTheme.typography.titleMedium)
                Glyph(R.drawable.ic_directions, null, tint = sr.onCobalt)
            }
        }
        item {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val home = s.saved.home; val work = s.saved.work
                Choice(if (home == null) "Ev ekle" else "Ev", false, Modifier.weight(1f), R.drawable.ic_home, onHold = { vm.push(Screen.Search(Target.HOME)) }) { if (home == null) vm.push(Screen.Search(Target.HOME)) else vm.goTo(home) }
                Choice(if (work == null) "İş ekle" else "İş", false, Modifier.weight(1f), R.drawable.ic_work_outline, onHold = { vm.push(Screen.Search(Target.WORK)) }) { if (work == null) vm.push(Screen.Search(Target.WORK)) else vm.goTo(work) }
            }
        }
        val center = s.city?.center
        val often = s.saved.visits.filter { v -> v.count > 1 && v.place != s.saved.home && v.place != s.saved.work && center != null && meters(v.place.lat, v.place.lon, center[0], center[1]) < 100_000 }.sortedByDescending { it.count }.take(4).map { it.place }
        val known = often.ifEmpty { s.city?.places.orEmpty() }
        if (known.isNotEmpty()) {
            item {
                if (often.isEmpty()) SectionTitle("Öne çıkan yerler")
                else Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
                    SectionTitle("Sık gittiklerin", Modifier.weight(1f))
                    TextButton({ editing = !editing }) { Text(if (editing) "Bitti" else "Düzenle", style = MaterialTheme.typography.labelLarge) }
                }
            }
            item {
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    known.forEach { p -> if (editing && often.isNotEmpty()) Choice(p.name, false, icon = R.drawable.ic_close, iconLabel = "Listeden çıkar") { vm.forgetVisit(p) } else Choice(p.name, false) { vm.goTo(p) } }
                }
            }
        }
        // Kullanıcı başka bir şehre gitmişse sor.
        val here = s.me?.let { m -> s.cities.filter { it.id != "tcdd" }.map { it to meters(m.lat, m.lon, it.center[0], it.center[1]) }.minByOrNull { it.second } }?.takeIf { it.second < 40_000 && it.first.id != s.city?.id }?.first
        val away = s.city != null && s.me != null && meters(s.me.lat, s.me.lon, s.city.center[0], s.city.center[1]) > 60_000
        if (here != null && away) item {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(sr.sunken).padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${here.name} yakınındasın.", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Choice("${here.name} seç", true) { vm.chooseCity(here) }
            }
        }
        val rail = s.lines.filter { it.mode != "bus" }
        val urgent = s.notices.filter { n -> rail.any { it.short == n.line } || s.saved.lines.any { it.line.short == n.line && it.city == s.city?.id } }
        if (urgent.isNotEmpty()) item {
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(sr.coralSoft).clickable { vm.push(Screen.Notices) }.padding(14.dp, 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(R.drawable.ic_info, null, tint = sr.coral)
                Text("${urgent.map { it.line }.distinct().take(4).joinToString(", ")} seferlerinde değişiklik var", Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.labelLarge, color = sr.ink)
                Glyph(R.drawable.ic_chevron_right, null, tint = sr.muted)
            }
        }
        val savedStops = s.saved.stops.filter { it.city == s.city?.id }
        val savedLines = s.saved.lines.filter { it.city == s.city?.id }
        if (savedStops.isNotEmpty() || savedLines.isNotEmpty()) {
            item { SectionTitle("Kaydettiklerin") }
            if (savedLines.isNotEmpty()) item {
                FlowRow(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    savedLines.forEach { PlateButton(it.line) { vm.push(Screen.Line(it.line.id)) } }
                }
            }
            savedStops.forEach { st ->
                item(key = "s" + st.id) { StopRow(st.name, st.mode, null) { vm.push(Screen.Stop(st.id)) } }
                s.boards[st.id]?.let(::merged)?.forEach { (r, later) -> item { DepartureRow(r, later, r.lineId?.let { id -> { vm.push(Screen.Line(id, st.id, r.head)) } }) } }
            }
        }
        item { SectionTitle("Yakındaki duraklar") }
        when {
            locationOff && s.me == null -> item { Note("Çevrendeki durakları görmek için konumunu aç.") }
            s.me == null -> item { Note("Konumun bekleniyor. Açık alanda daha hızlı bulunur.") }
            s.nearby.isEmpty() -> item { Note(if (s.cityLoading) "Duraklar yükleniyor." else if (s.stops.isEmpty()) "Duraklar yüklenemedi." else "Yakınında ${s.city?.name?.let { "$it " } ?: ""}durağı yok (1,2 km içinde).") }
        }
        s.nearby.forEach { n ->
            item(key = "n" + n.stop.id) { StopRow(n.stop.name, n.stop.mode, distance(n.meters)) { vm.push(Screen.Stop(n.stop.id)) } }
            n.rows?.let(::merged)?.forEach { (r, later) -> item { DepartureRow(r, later, r.lineId?.let { id -> { vm.push(Screen.Line(id, n.stop.id, r.head)) } }) } }
        }
        if (s.city != null && s.city.id != "tcdd" && "bus" !in s.city.modes) item { Note("${s.city.name} belediyesi otobüs verisi yayımlamıyor. Şimdilik yalnız raylı hatlar var.", Modifier.padding(top = 12.dp)) }
        if (rail.isNotEmpty()) {
            rail.groupBy { it.mode }.forEach { (mode, list) ->
                item { SectionTitle(modeName(mode)) }
                // Adı uzun hatlar (vapur, tren) tabela yerine satır olarak, önce ilk beşi.
                if (list.any { it.short.length > 9 }) {
                    val shown = if (mode in open) list else list.take(5)
                    items(shown, key = { "r" + it.id }) { l -> StopRow(l.long.ifBlank { l.short }, l.mode, null) { vm.push(Screen.Line(l.id)) } }
                    if (list.size > shown.size) item { TextButton({ open += mode }, Modifier.padding(start = 8.dp)) { Text("${list.size} hattın hepsini göster", style = MaterialTheme.typography.labelLarge) } }
                } else item {
                    FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        list.forEach { PlateButton(it) { vm.push(Screen.Line(it.id)) } }
                    }
                }
            }
        }
    }
}

@Composable
fun PlateButton(l: LineBrief, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).heightIn(min = 48.dp), contentAlignment = Alignment.Center) { LinePlate(l.short, l.mode, l.color, large = true, lineId = l.id) }
}

@Composable
fun StopRow(name: String, mode: String, note: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(modeIcon(mode), modeName(mode), tint = if (sr.dark) sr.ink else hex(modeHex(mode)))
        Text(name, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (note != null) Text(note, color = sr.muted, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun SheetHead(title: String, sub: String?, onClose: () -> Unit, saved: Boolean? = null, onSave: () -> Unit = {}, lead: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (lead != null) { lead(); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = if (lead == null) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) Text(sub, color = sr.muted, style = MaterialTheme.typography.bodySmall)
        }
        if (saved != null) IconButton(onSave) { Glyph(if (saved) R.drawable.ic_star else R.drawable.ic_star_border, if (saved) "Kaydedilenlerden çıkar" else "Kaydet", tint = if (saved) sr.cobalt else sr.muted) }
        IconButton(onClose) { Glyph(R.drawable.ic_close, "Kapat", tint = sr.muted) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StopSheet(s: UiState, vm: AppViewModel) {
    val stop = s.stop
    val here = stop?.let { Place(it.name, it.lat, it.lon, "stop") }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            val away = s.me?.let { m -> stop?.let { meters(m.lat, m.lon, it.lat, it.lon) } }?.takeIf { it < 50_000 }
            SheetHead(
                stop?.name ?: "Durak", listOfNotNull(stop?.code?.takeIf { it.isNotBlank() }?.let { "Durak no $it" }, away?.let { "${distance(it)} uzakta" }).joinToString(", "), { vm.goHome() },
                saved = stop?.let { x -> s.saved.stops.any { it.id == x.id } }, onSave = { stop?.let(vm::toggleStop) },
            )
        }
        if (here != null) item { GoButtons(here, vm) }
        val b = s.board
        if (b == null) item { if (s.liveFailed) Failure("Kalkışlar alınamadı. ${s.trouble}", vm::reload) else Busy() }
        else {
            if (s.liveFailed) item { Note("Bağlantı koptu. Gördüklerin ${(System.currentTimeMillis() - s.boardAt) / 60_000 + 1} dakika öncesine ait.") }
            when {
                b.rows.isEmpty() && !b.schedule && b.stop.lines.any { it.noSchedule } -> item { Note("Bu durağın sefer saatleri yayımlanmıyor. Aşağıda geçen hatları görebilirsin.") }
                b.rows.isEmpty() && !b.schedule -> item { Note("Sefer saatleri şu an alınamıyor.") }
                b.rows.isEmpty() -> item { Note("Yakın saatlerde bu duraktan kalkış yok.") }
            }
            s.old?.let { if (b.rows.any { r -> r.source == "schedule" }) item { Note(it) } }
            if (b.live == "failed") item { Note("Belediyenin canlı konum servisi yanıt vermiyor. Planlanan saatleri görüyorsun.") }
            items(merged(b.rows)) { (r, later) -> DepartureRow(r, later, r.lineId?.let { id -> { vm.push(Screen.Line(id, stop?.id, r.head)) } }) }
        }
        if (!stop?.lines.isNullOrEmpty()) {
            item { SectionTitle("Buradan geçen hatlar") }
            item {
                FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    stop!!.lines.forEach { l -> Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.push(Screen.Line(l.id, stop.id)) }.heightIn(min = 44.dp), contentAlignment = Alignment.Center) { LinePlate(l.short, l.mode, l.color, lineId = l.id) } }
                }
            }
        }
    }
}

@Composable
fun GoButtons(p: Place, vm: AppViewModel) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice("Buraya git", true, Modifier.weight(1f)) { vm.goTo(p) }
        Choice("Buradan yola çık", false, Modifier.weight(1f)) { vm.startFrom(p) }
    }
}

@Composable
fun Busy() = LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp), color = sr.cobalt, trackColor = sr.sunken)

@Composable
fun Failure(text: String, onRetry: (() -> Unit)? = null) {
    Row(Modifier.padding(16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(sr.coralSoft).padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = sr.ink)
        if (onRetry != null) TextButton(onRetry) { Text("Tekrar dene", color = sr.coral, style = MaterialTheme.typography.labelLarge) }
    }
}

@Composable
fun LineSheet(s: UiState, vm: AppViewModel) {
    val l = s.line
    var allTimes by remember(l?.id, s.dir) { mutableStateOf(false) }
    var allNews by remember(l?.id) { mutableStateOf(false) }
    val choosing = s.ride != null
    val from = s.ride?.from
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
        if (l == null) {
            item { SheetHead("Hat", null, { vm.goHome() }) }
            item { if (s.loading) Busy() else Failure("Hat bilgisi yüklenemedi. ${s.trouble}") { vm.reload() } }
            return@LazyColumn
        }
        val dir = l.dirs.getOrNull(s.dir)
        item {
            SheetHead(l.long.ifBlank { if (l.short.length > 9) l.short else modeName(l.mode) }, null, { vm.goHome() }, saved = s.saved.lines.any { it.line.id == l.id }, onSave = { vm.toggleLine(l) }, lead = { LinePlate(l.short, l.mode, l.color, large = true, lineId = l.id) })
        }
        val news = s.notices.filter { it.line == l.short }
        items(if (allNews) news else news.take(1)) { n ->
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(sr.coralSoft).clickable { allNews = !allNews }.padding(14.dp, 12.dp)) {
                Text(n.text, color = sr.ink, style = MaterialTheme.typography.bodyMedium, maxLines = if (allNews) 20 else 2, overflow = TextOverflow.Ellipsis)
                if (!allNews && news.size > 1) Text("${news.size - 1} duyuru daha", Modifier.padding(top = 4.dp), color = sr.coral, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (l.dirs.size > 1) item {
            Text("Hangi yöne gidiyorsun?", Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp), color = sr.muted, style = MaterialTheme.typography.labelMedium)
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp).height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                l.dirs.take(2).forEachIndexed { i, d -> Choice(d.head.ifBlank { d.stops.lastOrNull()?.name ?: "Yön ${i + 1}" }, i == s.dir, Modifier.weight(1f).fillMaxHeight()) { vm.setDir(i) } }
            }
        }
        if (l.live) item {
            val v = s.vehicles
            val fresh = v != null && !v.stale && !(s.liveFailed && System.currentTimeMillis() - s.vehiclesAt > 60_000)
            Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (fresh && v!!.vehicles.isNotEmpty()) { LiveMark(sr.live); Spacer(Modifier.width(8.dp)) }
                Text(
                    when {
                        v == null && s.liveFailed -> "Canlı konum şu an alınamıyor."
                        v == null -> "Otobüslerin yeri alınıyor."
                        v.vehicles.isEmpty() -> "Şu an konum gönderen otobüs yok."
                        !fresh -> "${v.vehicles.size} otobüsün eski konumu gösteriliyor."
                        else -> "${v.vehicles.size} otobüs şu an haritada"
                    }, color = if (fresh && v!!.vehicles.isNotEmpty()) sr.live else sr.muted, style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (l.live && !choosing && s.vehicles != null) item { ApproachCard(s, vm) }
        if (dir != null && dir.stops.size > 1) item {
            Choice(if (choosing) "Vazgeç" else "İneceğin durağı seç", !choosing, Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().heightIn(min = 52.dp), if (choosing) null else R.drawable.ic_flag) { vm.pickRide(!choosing) }
            if (!choosing) Note("İneceğin durağa yaklaşınca bildirim gelir.")
            if (choosing) {
                Text(if (from == null) "Hangi durakta bineceksin?" else "Hangi durakta ineceksin?", Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp), style = MaterialTheme.typography.titleMedium)
                if (from != null) Row(Modifier.padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text((if (s.ride?.aboard == true) "Şu an: " else "Biniş: ") + "${dir.stops.getOrNull(from)?.name}", Modifier.weight(1f), color = sr.muted)
                    TextButton(vm::changeBoarding) { Text("Değiştir", style = MaterialTheme.typography.labelLarge) }
                }
            }
        }
        if (!choosing) item { TimesBlock(l, s.times, s.timesFailed, s.old.takeIf { !l.approx }, allTimes) { allTimes = !allTimes } }
        if (dir != null) {
            if (s.ride?.aboard != true) item { SectionTitle("${dir.stops.size} durak") }
            val mine = (s.screen as? Screen.Line)?.stop ?: s.approach?.stop?.id
            val aboard = s.ride?.aboard == true
            val firstShown = if (aboard && from != null) from else 0
            itemsIndexed(dir.stops) { i, st ->
                // Otobüsteyken geçilen durakları kaydırmak gerekmesin.
                if (aboard && from != null && i < from) return@itemsIndexed
                val note = when {
                    choosing -> if (i == from) (if (aboard) "buradasın" else "biniş") else if (i == s.ride?.to) "iniş, hazırlanıyor" else null
                    st.id != mine -> null
                    (s.screen as? Screen.Line)?.stop != null -> "bu durak"
                    else -> "sana en yakın"
                }
                Box(Modifier.alpha(if (choosing && from != null && i < from) 0.45f else 1f)) {
                    StripStop(st.name, hex(lineHex(l.color, l.mode, l.id)), i == firstShown, i == dir.stops.lastIndex, note, i == firstShown || i == dir.stops.lastIndex || note != null) { if (choosing) vm.pickRideStop(i) else vm.push(Screen.Stop(st.id)) }
                }
            }
        }
    }
}

/** Hareketinden otobüste olduğu anlaşılınca sorar; "evet" iniş durağını seçtirir. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboardCard(hits: List<Aboard>, vm: AppViewModel) {
    val one = hits.singleOrNull()
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(sr.sunken).padding(16.dp)) {
        Text(if (one != null) "${one.line.short} hattında mısın?" else "Hangi hattasın?", style = MaterialTheme.typography.titleLarge)
        Text(if (one != null) "${one.line.dirs[one.dir].head} yönüne gidiyor gibisin. İneceğin durağı seç, yaklaşınca haber verelim." else "Bu yolda birden çok hat gidiyor. Seninkini seç, ineceğin durağa yaklaşınca haber verelim.", color = sr.muted)
        FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            hits.forEach { h -> Choice(if (one != null) "Evet, durağımı seç" else h.line.short, true) { vm.onBoard(h) } }
            Choice(if (one != null) "Hayır" else "Hiçbiri", false) { vm.notOnBoard() }
        }
    }
}

/** Durağıma gelen en yakın araç ve onu haritada izleme düğmesi. */
@Composable
private fun ApproachCard(s: UiState, vm: AppViewModel) {
    val a = s.approach; val l = s.line ?: return
    val following = s.follow != null
    if (a == null && !following) {
        if (s.me != null && s.vehicles?.vehicles?.isNotEmpty() == true) Note("Şu an bu yönde sana doğru gelen ${l.short} görünmüyor. Haritada bir otobüse dokunup izleyebilirsin.")
        return
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(sr.sunken).padding(16.dp)) {
        Text(if (following) "İzlediğin ${l.short}" else if (a!!.walk != null) "Sana en yakın ${l.short}" else "Durağa en yakın ${l.short}", color = sr.live, style = MaterialTheme.typography.labelMedium)
        Text(
            when {
                a == null -> if (s.vehicles?.vehicles?.any { it.id == s.follow } == true) "Haritada izleniyor" else "Konumu şu an gelmiyor"
                a.stopsAway < 0 -> "Durağını geçti"
                a.stopsAway == 0 || a.minutes < 1 -> "Durağa geliyor"
                else -> "${a.stopsAway} durak uzakta, yaklaşık ${a.minutes} dk"
            }, style = MaterialTheme.typography.titleLarge,
        )
        if (a != null) Text(a.stop.name + (a.walk?.let { " durağı, sana ${distance(it)}" } ?: " durağı"), color = sr.muted)
        val age = a?.let { (it.vehicle.ageMs - (s.vehicles?.ageMs ?: 0) + System.currentTimeMillis() - s.vehiclesAt) / 1000 }
        if (a != null) Text(listOfNotNull(a.nextMinutes?.let { "Bir sonraki yaklaşık $it dk sonra" }, age?.let { "konum ${if (it < 90) "$it sn" else "${it / 60} dk"} önce" }).joinToString(", ").replaceFirstChar { it.uppercase(TR) }, color = sr.muted, style = MaterialTheme.typography.bodySmall)
        Choice(if (following) "İzlemeyi bırak" else "Otobüsü haritada izle", !following, Modifier.padding(top = 12.dp).fillMaxWidth(), if (following) null else R.drawable.ic_directions_bus) { vm.follow(if (following) null else a!!.vehicle.id) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimesBlock(l: LineDetail, t: Times?, offline: Boolean, ended: String?, all: Boolean, toggle: () -> Unit) {
    if (ended != null) Note(ended)
    if (l.noSchedule) { Note("Bu hattın sefer saatleri yayımlanmıyor."); return }
    if (t == null) { if (offline) Note("Kalkış saatleri açılamadı."); return }
    if (t.times.isEmpty()) { Note("Bugün bu hattın seferi görünmüyor."); return }
    val now = clock(java.time.Instant.now().toString())
    // Gece yarısından sonraki seferler listenin sonundadır.
    val key = { x: String -> if (x < "03:00") "9$x" else x }
    val next = t.times.filter { key(it) >= key(now) }
    SectionTitle((if (t.from.isBlank()) "İlk duraktan kalkış" else "${t.from} durağından geçiş") + if (l.approx) " (yaklaşık)" else "")
    // Geçen seferler sona alınır; sıradaki hep başta.
    val shown = if (all) next + (t.times - next.toSet()) else next.take(8)
    if (next.size > 1) Text("Bugünkü son sefer ${next.last()}", Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp), color = sr.muted, style = MaterialTheme.typography.bodySmall)
    if (shown.isEmpty()) Note("Bugünkü son sefer ${t.times.last()} idi.")
    FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        shown.forEach { Text(it, fontFamily = Narrow, fontWeight = if (it == next.firstOrNull()) FontWeight.ExtraBold else FontWeight.Medium, fontSize = 20.sp, color = if (it in next) sr.ink else sr.muted) }
    }
    if (t.times.size > shown.size || all) TextButton(toggle, Modifier.padding(start = 8.dp)) { Text(if (all) "Sadece sıradakiler" else "Bugünün ${t.times.size} seferini göster", style = MaterialTheme.typography.labelLarge) }
}

/** Araç içindeki hat şeridi gibi: kalın renkli çizgi üstünde duraklar. */
@Composable
fun StripStop(name: String, color: Color, first: Boolean, last: Boolean, note: String? = null, strong: Boolean = first || last, onClick: (() -> Unit)? = null) {
    val hole = sr.surface
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).height(IntrinsicSize.Min).heightIn(min = 46.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(24.dp).fillMaxHeight()) {
            val x = size.width / 2; val y = size.height / 2
            drawLine(color, Offset(x, if (first) y else 0f), Offset(x, if (last) y else size.height), 9.dp.toPx())
            drawCircle(color, (if (strong) 9 else 6).dp.toPx(), Offset(x, y))
            drawCircle(hole, (if (strong) 5 else 3).dp.toPx(), Offset(x, y))
        }
        Text(name, Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp), style = if (strong) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
        if (note != null) Text(note, fontFamily = Narrow, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = if (strong) sr.ink else sr.muted)
    }
}

@Composable
fun PlaceSheet(p: Place, vm: AppViewModel) {
    Column(Modifier.fillMaxWidth().padding(bottom = 32.dp)) {
        SheetHead(p.name, p.area, { vm.goHome() })
        GoButtons(p, vm)
    }
}

@Composable
fun PickOnMapSheet(target: Target, s: UiState, vm: AppViewModel) {
    val sub = when (target) {
        Target.HOME -> "Ev konumu"
        Target.WORK -> "İş konumu"
        Target.FROM -> "Başlangıç noktası"
        Target.TO -> "Varış noktası"
        Target.ANY -> "Haritadan seçilen nokta"
    }
    val title = s.pickLabel.ifBlank { if (s.pickBusy) "Adres bakılıyor..." else "Haritayı kaydır veya binaya dokun" }
    Column(Modifier.fillMaxWidth().padding(bottom = 28.dp)) {
        SheetHead(title, sub, { vm.back() })
        Button(
            onClick = { vm.confirmMapPick(target) },
            enabled = s.pickCenter != null,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp).heightIn(min = 52.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = sr.cobalt, contentColor = sr.onCobalt),
        ) {
            Text("Bu noktayı seç", style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
fun JourneyCard(j: ActiveJourney, vm: AppViewModel, onNext: (() -> Unit)? = null, onClick: () -> Unit) {
    val leg = j.route.legs.getOrNull(j.state.leg)
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(sr.sunken).clickable(onClick = onClick).padding(16.dp)) {
        Text(if (j.state.done) "Yolculuk tamamlandı" else "Aktif yolculuk", color = sr.cobalt, style = MaterialTheme.typography.labelMedium)
        Text(
            when {
                j.state.done || leg == null -> "Hedefine ulaştın"
                leg.isRide && j.state.riding -> if (j.state.stopsLeft == 0) "Bu durakta in" else if (j.state.stopsLeft == 1) "Sıradaki durakta in" else "${j.state.stopsLeft} durak sonra in"
                leg.isRide -> "${leg.anyLine()} bekleniyor"
                else -> "${distance(leg.meters.toDouble())} yürü"
            }, style = MaterialTheme.typography.titleLarge,
        )
        if (leg != null && !j.state.done) Text(
            if (leg.isRide && j.state.riding) "${leg.to.name}${if (j.state.estimated) ". GPS sinyali yok, tahmini konum" else ""}" else if (leg.isRide) "${leg.from.name}, ${clock(leg.from.time)}" else leg.to.name.takeIf { it != "END" } ?: "Hedefin", color = sr.muted,
        )
        if (onNext != null && leg != null && !j.state.done) {
            if (leg.isRide && !j.state.riding) ArrivalList(leg, null, vm, Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 6.dp).offset(x = (-12).dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val last = j.state.leg == j.route.legs.lastIndex
                TextButton(onNext) { Text(if (leg.isRide) (if (j.state.riding) "Araçtan indim" else "Araca bindim") else if (last) "Hedefe ulaştım" else "Durağa ulaştım", style = MaterialTheme.typography.labelLarge) }
                if (j.undo) TextButton(JourneyService::undo) { Text("Geri al", style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}

/** Konum yokken her açılışta ve her ekranda yeniden istenebilir. */
@Composable
fun LocationCard(need: String, ask: () -> Unit) {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(sr.sunken).padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(need, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.bodyMedium)
        Choice("Konumu aç", true, onClick = ask)
    }
}

/** Saatler eskiyse söylenecek söz. */
val UiState.old: String? get() = city?.scheduleEnded?.let { "Bu tarifenin süresi ${day(it)} günü doldu. Yenisi yayımlanana kadar saatler değişmiş olabilir." }
    ?: made?.takeIf { it.isBefore(java.time.LocalDate.now().minusDays(45)) }?.let { "Bu saatler ${day(it.toString())} günü hazırlandı, değişmiş olabilir. Ayarlar'dan verileri güncelleyebilirsin." }
