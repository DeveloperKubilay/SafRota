package com.safrota.app

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Haritanın üstünü kaplayan sayfa; dokunuşlar alttaki haritaya geçmez. */
@Composable
fun Modifier.page() = fillMaxSize().background(sr.surface).pointerInput(Unit) {}

@Composable
private fun Page(title: String, onBack: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.page().statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = if (onBack == null) 20.dp else 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconButton(onBack) { Glyph(R.drawable.ic_arrow_back, "Geri") }
            Text(title, style = MaterialTheme.typography.titleLarge)
        }
        content()
    }
}

/** Dokununca en yakındakiler sıralanır; yerel yer verisinden gelir. */
private val NEARBY = listOf("Market", "Kafe", "Lokanta", "ATM", "Fırın", "Pastane", "Eczane", "Hastane", "Tuvalet", "Cami", "Otopark")

@Composable
fun SearchScreen(target: Target, s: UiState, vm: AppViewModel) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(s.query, TextRange(s.query.length))) }
    val q = field.text
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var pendingAutoPick by remember { mutableStateOf(false) }
    val local by produceState(SearchResult(), q, s.stops, s.lines) { value = vm.search(q) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(q) { vm.find(q) }
    // Rota seçerken durak bir yerdir; genel aramada durağın sayfası açılır.
    fun stop(p: StopPlace) = if (target == Target.ANY) vm.push(Screen.Stop(p.id)) else vm.pick(target, Place(p.name, p.lat, p.lon, "stop", "Durak"))
    // "Nereye?" kutusuna hat yazan da hattını bulsun.
    val nearby = NEARBY.any { it.equals(q.trim(), true) }
    // "kadikoy" yazan yeri arıyordur, "19F" yazan hattı.
    val lineFirst = q.any { it.isDigit() } || local.lines.any { fold(it.short) == fold(q.trim()) }
    // Seçili şehrin durakları zaten yukarıda; aramadan gelen aynı istasyon ikinci kez yazılmaz.
    val known = if (nearby) emptySet() else local.stops.mapTo(HashSet()) { it.key }
    val displayedPlaces = s.found
        .filterNot { it.kind == "stop" && fold(it.name) in known }
        .let { f -> if (nearby && s.me != null) f.sortedBy { meters(s.me.lat, s.me.lon, it.lat, it.lon) } else f }
    fun pickFirst(): Boolean {
        if (q.trim().isEmpty()) return false
        val canLine = !nearby && (target == Target.ANY || target == Target.TO)
        return when {
            lineFirst && canLine && local.lines.isNotEmpty() -> { vm.push(Screen.Line(local.lines.first().id)); true }
            !nearby && local.stops.isNotEmpty() -> { stop(local.stops.first()); true }
            displayedPlaces.isNotEmpty() -> { vm.pick(target, displayedPlaces.first()); true }
            !lineFirst && canLine && local.lines.isNotEmpty() -> { vm.push(Screen.Line(local.lines.first().id)); true }
            else -> false
        }
    }
    LaunchedEffect(pendingAutoPick, s.query, s.finding, local, s.found) {
        if (pendingAutoPick && s.query == q && !s.finding) {
            pendingAutoPick = false
            pickFirst()
        }
    }

    Column(Modifier.page().statusBarsPadding().imePadding()) {
        Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ vm.back() }) { Glyph(R.drawable.ic_arrow_back, "Geri") }
            Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(sr.sunken).heightIn(min = 52.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (q.isEmpty()) Text(
                        when (target) { Target.FROM -> "Nereden?"; Target.TO -> "Nereye?"; Target.HOME -> "Evinin adresi"; Target.WORK -> "İşinin adresi"; Target.ANY -> "Hat, durak veya yer" },
                        color = sr.muted, style = MaterialTheme.typography.bodyLarge,
                    )
                    BasicTextField(
                        field,
                        { field = it; pendingAutoPick = false },
                        Modifier.fillMaxWidth().focusRequester(focus),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = sr.ink),
                        singleLine = true,
                        cursorBrush = SolidColor(sr.cobalt),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            focusManager.clearFocus()
                            if (q.trim().isNotEmpty()) {
                                if (s.query == q && !s.finding) pickFirst()
                                else {
                                    pendingAutoPick = true
                                    vm.find(q, immediate = true)
                                }
                            }
                        }),
                    )
                }
                if (q.isNotEmpty()) IconButton({ field = TextFieldValue(); pendingAutoPick = false }) { Glyph(R.drawable.ic_close, "Temizle", tint = sr.muted) }
            }
        }
        LazyColumn(contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            if (q.isBlank()) {
                if (target == Target.FROM || (target in setOf(Target.HOME, Target.WORK) && s.me != null)) item { PlaceRow(R.drawable.ic_my_location, "Bulunduğun yer", "") { vm.useMyLocation(target) } }
                item { PlaceRow(R.drawable.ic_place, "Haritadan seç", "Haritayı kaydırıp tam binayı işaretle") { vm.push(Screen.PickOnMap(target)) } }
                if (target == Target.ANY || target == Target.TO) item {
                    Column(Modifier.padding(bottom = 8.dp)) {
                        SectionTitle("Sana en yakın", Modifier.padding(top = 0.dp))
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NEARBY.forEach { n -> Choice(n, false) { field = TextFieldValue(n, TextRange(n.length)) } }
                        }
                    }
                }
                if (target == Target.FROM || target == Target.TO) {
                    s.saved.home?.let { p -> item { PlaceRow(R.drawable.ic_home, "Ev", p.name) { vm.pick(target, p) } } }
                    s.saved.work?.let { p -> item { PlaceRow(R.drawable.ic_work_outline, "İş", p.name) { vm.pick(target, p) } } }
                }
                // Başka şehirdeki eski aramalar burada işe yaramaz.
                val center = s.city?.center
                items(s.saved.recents.filter { center == null || meters(it.lat, it.lon, center[0], center[1]) < 120_000 }) { p -> PlaceRow(R.drawable.ic_history, p.name, p.area) { vm.pick(target, p) } }
                item { Note("İpucu: kapı numarası için cadde/sokak adını da yazabilir ya da Haritadan seçebilirsin.", Modifier.padding(top = 12.dp)) }
                return@LazyColumn
            }
            if (s.finding && (local.lines.isNotEmpty() || local.stops.isNotEmpty() || s.found.isNotEmpty())) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), color = sr.cobalt, trackColor = sr.sunken) }
            }
            fun lineRows() { if (!nearby && (target == Target.ANY || target == Target.TO)) items(local.lines, key = { it.id }) { l ->
                Row(Modifier.fillMaxWidth().clickable { vm.push(Screen.Line(l.id)) }.heightIn(min = 54.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    LinePlate(l.short, l.mode, l.color, lineId = l.id)
                    Text(l.long.ifBlank { l.short }, Modifier.padding(start = 14.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            } }
            if (lineFirst) lineRows()
            if (!nearby) items(local.stops, key = { it.id }) { p -> PlaceRow(modeIcon(p.mode), p.name, listOf(if (p.mode == "bus") "Durak" else "${modeName(p.mode)} durağı", p.code).filter { it.isNotBlank() }.joinToString(" ")) { stop(p) } }
            items(displayedPlaces) { p -> PlaceRow(if (p.kind == "stop") modeIcon(p.mode.ifBlank { "bus" }) else R.drawable.ic_place, p.name, listOfNotNull(p.area.ifBlank { null }, s.me?.let { m -> meters(m.lat, m.lon, p.lat, p.lon) }?.takeIf { it < 60_000 }?.let(::distance)).joinToString(", ")) { vm.pick(target, p) } }
            if (!lineFirst) lineRows()
            if (local.lines.isEmpty() && local.stops.isEmpty() && s.found.isEmpty()) item {
                if (s.finding) Busy()
                else if (s.findFailed) Failure("Arama yapılamadı. ${s.trouble}") { vm.find(q) }
                else Column {
                    Note(
                        if (q.any { it.isDigit() }) "“$q” bulunamadı. Kapı numarası için sokak veya cadde adını da ekle (ör. Atatürk Cd. No 12) ya da haritada işaretle."
                        else "“$q” için sonuç yok. Yazımı kontrol et ya da haritada işaretle.",
                        Modifier.padding(top = 12.dp),
                    )
                    PlaceRow(R.drawable.ic_place, "Haritadan seç", "Haritayı kaydırıp tam binayı işaretle") { vm.push(Screen.PickOnMap(target)) }
                }
            } else if (looksLikeAddress(q.trim()) && !s.finding && s.found.isNotEmpty()) {
                item { PlaceRow(R.drawable.ic_place, "Aradığın bina çıkmadı mı? Haritadan seç", "Haritayı kaydırıp tam binayı işaretle") { vm.push(Screen.PickOnMap(target)) } }
            }
        }
    }
}

@Composable
private fun PlaceRow(icon: Int, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, null, tint = sr.muted)
        Column(Modifier.padding(start = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, color = sr.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun CitiesScreen(s: UiState, vm: AppViewModel) {
    val first = s.city == null
    Page(if (first) "Hangi şehirdesin?" else "Şehir seç", if (first) null else ({ vm.back(); Unit })) {
        if (s.cities.isEmpty()) { if (s.retry) Failure(s.message ?: "Şehirler yüklenemedi.", vm::start) else Busy(); return@Page }
        val sorted = s.me?.let { m -> s.cities.sortedBy { meters(m.lat, m.lon, it.center[0], it.center[1]) + if (it.id == "tcdd") 1e9 else 0.0 } } ?: s.cities
        LazyColumn(contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            items(sorted, key = { it.id }) { c ->
                Row(Modifier.fillMaxWidth().clickable { vm.chooseCity(c) }.heightIn(min = 62.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, style = MaterialTheme.typography.titleMedium)
                            if (c.live) { Spacer(Modifier.width(10.dp)); LiveMark(sr.live); Text("canlı otobüs", Modifier.padding(start = 4.dp), color = sr.live, style = MaterialTheme.typography.labelMedium) }
                        }
                        Text("${c.lines} hat, ${String.format(TR, "%,d", c.stops)} durak", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("metro", "tram", "train", "ferry", "cable", "bus").filter { it in c.modes }.forEach { Glyph(modeIcon(it), modeName(it), Modifier.size(20.dp), if (sr.dark) sr.muted else hex(modeHex(it))) }
                    }
                    if (c.id == s.city?.id) Glyph(R.drawable.ic_check, "Seçili", Modifier.padding(start = 10.dp), sr.cobalt)
                }
            }
        }
    }
}

@Composable
fun NoticesScreen(s: UiState, vm: AppViewModel) {
    Page("Sefer değişiklikleri", { vm.back() }) {
        if (s.notices.isEmpty()) { Note("Şu an duyuru yok."); return@Page }
        LazyColumn(contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            items(s.notices) { n ->
                val l = s.lines.firstOrNull { it.short == n.line }
                Row(Modifier.fillMaxWidth().then(if (l != null) Modifier.clickable { vm.push(Screen.Line(l.id)) } else Modifier).padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
                    LinePlate(n.line, l?.mode ?: "bus", l?.color ?: "")
                    Text(n.text, Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = sr.line)
            }
        }
    }
}

@Composable
fun SettingsScreen(s: UiState, vm: AppViewModel) {
    var sure by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val offline by vm.offline.state.collectAsStateWithLifecycle()
    val mapCatalog by vm.offline.catalog.collectAsStateWithLifecycle()
    val dataUpdate by vm.updater.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.offline.loadCatalog() }
    var showAllProvinces by rememberSaveable { mutableStateOf(false) }
    var provinceQuery by rememberSaveable { mutableStateOf("") }
    Page("Ayarlar", { vm.back() }) {
        LazyColumn(contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            item { SectionTitle("Ev ve iş", Modifier.padding(top = 0.dp)) }
            item { SavedPlaceRow("Ev", R.drawable.ic_home, s.saved.home, { vm.push(Screen.Search(Target.HOME)) }, { vm.forget(Target.HOME) }) }
            item { SavedPlaceRow("İş", R.drawable.ic_work_outline, s.saved.work, { vm.push(Screen.Search(Target.WORK)) }, { vm.forget(Target.WORK) }) }
            item { SectionTitle("Çevrimdışı harita") }
            val pinnedIds = buildSet {
                addAll(offline.keys)
                vm.offline.provinceAt(s.me)?.id?.let(::add)
                provinceOf(s.city?.id)?.let(::add)
            }
            val pinned = vm.offline.provinces.filter { it.id in pinnedIds }
            items(pinned, key = { "pin_${it.id}" }) { p -> OfflineRow(p, offline[p.id], mapCatalog[p.id], { vm.download(p.id) }, { vm.cancelOffline(p.id) }, { vm.deleteOffline(p.id) }) }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Choice(if (showAllProvinces) "Gizle" else "Tüm 81 il", showAllProvinces, Modifier.fillMaxWidth(), icon = if (showAllProvinces) R.drawable.ic_expand_more else R.drawable.ic_download) {
                        showAllProvinces = !showAllProvinces
                    }
                }
            }
            if (showAllProvinces) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).clip(RoundedCornerShape(12.dp)).background(sr.sunken).heightIn(min = 46.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f)) {
                            if (provinceQuery.isEmpty()) Text("İl ara (Ankara, Antalya, Trabzon...)", color = sr.muted, style = MaterialTheme.typography.bodyMedium)
                            BasicTextField(provinceQuery, { provinceQuery = it }, Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodyMedium.copy(color = sr.ink), singleLine = true, cursorBrush = SolidColor(sr.cobalt))
                        }
                        if (provinceQuery.isNotEmpty()) IconButton({ provinceQuery = "" }) { Glyph(R.drawable.ic_close, "Temizle", tint = sr.muted) }
                    }
                }
                val qFold = fold(provinceQuery.trim())
                val others = vm.offline.provinces.filter { p ->
                    if (qFold.isEmpty()) p.id !in pinnedIds
                    else qFold in fold(p.name) || qFold in p.id || qFold.toIntOrNull() == p.plate
                }
                if (others.isEmpty()) item { Note("Eşleşen il bulunamadı.") }
                else items(others, key = { "all_${it.id}" }) { p -> OfflineRow(p, offline[p.id], mapCatalog[p.id], { vm.download(p.id) }, { vm.cancelOffline(p.id) }, { vm.deleteOffline(p.id) }) }
            }
            item { Note("Rota, sefer saatleri ve temel yer araması internetsiz çalışır. Haritayı indirmezsen yalnız baktığın bölgeler anlık çekilir. Türkiye'nin 81 ilinden istediğini tam il sınırıyla indirip internetsiz kullanabilirsin; indirdiğin iller yeni sürüm çıkınca Wi-Fi'da güncellenir.") }
            item { SectionTitle("Sefer ve yer verileri") }
            item {
                val busy = dataUpdate is DataUpdateState.Checking || dataUpdate is DataUpdateState.Downloading
                val statusText = when (val st = dataUpdate) {
                    DataUpdateState.Checking -> "Kontrol ediliyor..."
                    DataUpdateState.Downloading -> "Güncel veriler indiriliyor..."
                    DataUpdateState.Updated -> "Veriler güncellendi."
                    DataUpdateState.UpToDate -> "Verilerin güncel."
                    is DataUpdateState.Failed -> st.message
                    DataUpdateState.Idle -> "Sefer saatleri ve yer verileri uygulama güncellemesi olmadan otomatik yenilenir."
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(statusText, Modifier.weight(1f).padding(end = 12.dp), color = if (dataUpdate is DataUpdateState.Failed) sr.coral else sr.muted, style = MaterialTheme.typography.bodySmall)
                    if (!busy) Choice("Denetle", false, icon = R.drawable.ic_refresh, onClick = vm::checkDataUpdates)
                }
            }
            item { SectionTitle("İnme uyarısı") }
            item {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Switch) { vm.setVoiceHeadphonesOnly(!s.saved.voiceHeadphonesOnly) }.heightIn(min = 60.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Sadece kulaklıkta sesli söyle", style = MaterialTheme.typography.titleSmall)
                        Text("Açıkken yalnız kulaklıkta konuşur; kapatırsan telefon hoparlöründen de söyler.", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(s.saved.voiceHeadphonesOnly, null)
                }
            }
            item { SectionTitle("Gizlilik") }
            item { Note("Reklam, takip ve hesap yok. Evin, işin, aramaların ve sık gittiğin yerler yalnız bu telefonda saklanır. Rota hesabı tamamen telefonunda yapılır, SafRota'nın sunucusu yoktur. Ev/İş konumların \"Bulunduğun yer\" veya \"Haritadan seç\" ile eklenirken koordinatın ağa gönderilmez. İnternet bağlıyken yazdığın yer/adres aramaları yaklaşık bölge bilgisiyle (~1 km) cihazın adres çözücüsüne (Android Geocoder) ve OpenStreetMap (Photon) servisine; diğer noktaları haritadan seçerken işaretlediğin noktanın adı ise o noktanın koordinatıyla adres çözücüye sorulur. Canlı otobüs ve duyurular belediyeden alınır, belediyeye konumun değil baktığın hat ya da durak gider.") }
            item { TextButton({ if (sure) { vm.clearPlaces(); sure = false } else sure = true }, Modifier.padding(start = 8.dp)) { Text(if (sure) "Emin misin? Silmek için bir daha dokun" else "Ev, iş, son aramalar ve sık gidilenleri sil", style = MaterialTheme.typography.labelLarge, color = sr.coral) } }
            item { SectionTitle("Sorun bildir") }
            item { Note("Yanlış saat, kaçan uyarı ya da çökme gördüysen yaz. Mesaja uygulama sürümü, telefon modeli, seçili şehir ve varsa son çökmenin kaydı eklenir; konumun ve adreslerin eklenmez. Kime göndereceğini sen seçersin.") }
            item { Choice("Sorun bildir", false, Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth().heightIn(min = 52.dp), R.drawable.ic_share) { Report.send(context, s.city?.name) } }
            item { SectionTitle("Hakkında") }
            item {
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SafRota ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleSmall)
                    Text("Harita: © OpenStreetMap katkıcıları (ODbL 1.0), © OpenMapTiles, OpenFreeMap, MapLibre Native, Planetiler / PMTiles", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    Text("Adres arama: Android Geocoder, Photon (Komoot / OpenStreetMap)", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    Text("Uydu: Esri World Imagery (Powered by Esri, Maxar, Earthstar Geographics).", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    Text("Dükkân ve kurumlar: Overture Maps Foundation (CDLA-Permissive-2.0). Bir kısmı © 2024 Foursquare Labs, Inc. (Apache 2.0).", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                    s.made?.let { Text("Sefer saatleri ${day(it.toString())} ${it.year} günü hazırlandı. Yeni saat ve yer verileri otomatik güncellenir.", color = sr.muted, style = MaterialTheme.typography.bodySmall) }
                    s.city?.source?.takeIf { it.isNotBlank() }?.let { Text("${s.city.name} ulaşım verisi: $it", color = sr.muted, style = MaterialTheme.typography.bodySmall) }
                    Text("Yazı tipi: Sofia Sans ve Noto Sans (OFL 1.1). Simgeler: Material Icons (Apache 2.0).", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun SavedPlaceRow(label: String, icon: Int, p: Place?, onChange: () -> Unit, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onChange).heightIn(min = 60.dp).padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, null, tint = sr.cobalt)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(p?.name ?: "Henüz eklenmedi", color = sr.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        var sure by remember(p) { mutableStateOf(false) }
        if (sure) { Choice("Sil", true, onClick = onDelete); Spacer(Modifier.width(8.dp)); Choice("Vazgeç", false) { sure = false } }
        else {
            if (p != null) IconButton({ sure = true }) { Glyph(R.drawable.ic_delete, "$label adresini sil", tint = sr.muted) }
            Choice(if (p == null) "Ekle" else "Değiştir", false, onClick = onChange)
        }
    }
}

@Composable
private fun OfflineRow(p: Province, st: OfflineState?, info: MapPackInfo?, onDownload: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit) {
    var sure by remember(p.id) { mutableStateOf(false) }
    val sizeMb = info?.bytes?.takeIf { it > 0 }?.let { maxOf(1L, it / 1_000_000L) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(p.name, style = MaterialTheme.typography.titleSmall)
            when (st) {
                null -> Text(if (sizeMb != null) "İndirilmedi, $sizeMb MB (tüm il)" else "İndirilmedi (tüm il)", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                is OfflineState.Downloading -> LinearProgressIndicator({ st.percent / 100f }, Modifier.fillMaxWidth().padding(top = 8.dp), color = sr.cobalt, trackColor = sr.sunken)
                is OfflineState.Ready -> Text("Telefonunda, ${st.megabytes} MB", color = sr.muted, style = MaterialTheme.typography.bodySmall)
                is OfflineState.Failed -> Text("İndirilemedi: ${st.message}", color = sr.coral, style = MaterialTheme.typography.bodySmall)
            }
        }
        when (st) {
            is OfflineState.Downloading -> { Text("%${st.percent}", Modifier.padding(end = 8.dp), fontFamily = Narrow, style = MaterialTheme.typography.titleSmall); Choice("İptal", false, onClick = onCancel) }
            is OfflineState.Ready -> if (sure) { Choice("Sil", true) { sure = false; onDelete() }; Spacer(Modifier.width(8.dp)); Choice("Vazgeç", false) { sure = false } } else IconButton({ sure = true }) { Glyph(R.drawable.ic_delete, "${p.name} haritasını sil", tint = sr.muted) }
            else -> Choice(if (st is OfflineState.Failed) "Tekrar dene" else "İndir", false, icon = R.drawable.ic_download, onClick = onDownload)
        }
    }
}
