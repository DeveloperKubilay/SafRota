package com.safrota.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre

class MainActivity : ComponentActivity() {
    // Uygulama Türkçe; sistem bileşenleri (saat seçici gibi) de telefon dili ne olursa olsun Türkçe yazsın.
    override fun attachBaseContext(base: Context) {
        val c = Configuration(base.resources.configuration).apply { setLocale(TR) }
        super.attachBaseContext(base.createConfigurationContext(c))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Report.watch(this)
        JourneyService.revive(this)
        MapLibre.getInstance(this)
        enableEdgeToEdge()
        setContent { SafRotaTheme { CompositionLocalProvider(LocalContentColor provides sr.ink) { App() } } }
    }
}

@Composable
private fun App(vm: AppViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    val journey by JourneyService.current.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var locate by remember { mutableIntStateOf(0) }
    var need by remember { mutableStateOf(vm.locator.need()) }
    // İzin iki kez reddedilince Android pencereyi hiç açmadan "hayır" der; o zaman düğme uygulama ayarına götürür.
    var askedAt by remember { mutableLongStateOf(0L) }
    var couldAsk by remember { mutableStateOf(false) }
    fun mayAsk() = (context as? android.app.Activity)?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) == true
    fun asking() { askedAt = SystemClock.elapsedRealtime(); couldAsk = mayAsk() }
    var asksAlone by remember { mutableStateOf(false) } // açılışta kendiliğinden sorulan izin ayarlara götürmez
    fun denied(text: String) {
        if (!asksAlone) vm.say(text)
        if (!asksAlone && !couldAsk && !mayAsk() && SystemClock.elapsedRealtime() - askedAt < 3_000) runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        need = vm.locator.need()
        if (granted.values.none { it }) denied("Konum kapalı kaldı. Açmak için: İzinler, Konum, Uygulamayı kullanırken izin ver.")
        else {
            vm.startLocating(force = true)
            if (granted[Manifest.permission.ACCESS_FINE_LOCATION] != true) denied("Yalnız yaklaşık konum açık. Tam konum için: İzinler, Konum, Tam konumu kullan.")
            else if (!vm.locator.enabled()) runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            locate++
        }
    }
    val askLocation = { asksAlone = false; asking(); permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
    val journeyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        need = vm.locator.need()
        val r = vm.state.value.route
        val exact = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!exact) denied("İnme uyarısı için tam konum izni gerekiyor. Yaklaşık konum durakları ayırt edemez.")
        else if (r != null) {
            JourneyService.start(context, r, r.aboard); vm.startLocating(force = true)
            if (!vm.locator.enabled()) runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            else if (!JourneyService.alertsVisible(context)) vm.say("Bildirimler kapalı: inme uyarısını göremezsin. Telefon ayarlarından SafRota bildirimlerini aç.")
        }
    }
    var askedExact by remember { mutableStateOf(false) }
    fun remind() {
        val r = vm.state.value.route ?: return
        if (!(context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()) {
            vm.say("Bildirimler kapalı, hatırlatma görünmez. Telefon ayarlarından SafRota bildirimlerini aç.")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && !Reminder.exact(context) && !askedExact) {
            askedExact = true
            vm.say("Tam vaktinde haber vermemiz için alarm iznini aç, sonra yeniden dokun. Açmazsan birkaç dakika oynayabilir.")
            runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:${context.packageName}"))) }
        } else vm.remind(r)
    }
    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) remind() else vm.say("Hatırlatma için bildirim izni gerekiyor. Telefon ayarlarından açabilirsin.")
    }
    LifecycleStartEffect(vm) {
        val was = need
        need = vm.locator.need()
        if (was != null && need == null) vm.say(null) // "konum kapalı" uyarısı artık geçersiz
        vm.setVisible(true)
        onStopOrDispose { vm.setVisible(false) }
    }
    // İzin yoksa her açılışta bir kez sorulur; iki kez "hayır" denince Android sormayı bırakır, karttaki düğme ayarlara götürür.
    var greeted by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(s.cities.isNotEmpty()) {
        if (s.cities.isNotEmpty() && !greeted && !vm.locator.allowed()) { greeted = true; askLocation(); asksAlone = true }
    }
    BackHandler(s.stack.size > 1 && !(s.screen == Screen.Cities && s.city == null)) { vm.back() }

    val density = LocalDensity.current
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    var headphonesConnected by remember { mutableStateOf(isHeadphonesConnected(audio)) }
    val speakerMode by JourneyService.speaker.collectAsStateWithLifecycle()
    DisposableEffect(audio) {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { headphonesConnected = isHeadphonesConnected(audio) }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { headphonesConnected = isHeadphonesConnected(audio) }
        }
        audio.registerAudioDeviceCallback(cb, null)
        onDispose { audio.unregisterAudioDeviceCallback(cb) }
    }

    val baseScreen = s.stack.lastOrNull { it !is Screen.Search && it !in setOf(Screen.Plan, Screen.Cities, Screen.Settings, Screen.Notices) } ?: Screen.Home
    val sheetKey: Any = when (baseScreen) {
        is Screen.PlaceView -> Triple("place", baseScreen.place.lat, baseScreen.place.lon)
        is Screen.RouteView -> Triple("route", baseScreen.route.start, baseScreen.route.end)
        else -> baseScreen
    }
    var pickingLook by remember { mutableStateOf(false) }

    val covered = s.screen is Screen.Search || s.screen in setOf(Screen.Plan, Screen.Cities, Screen.Settings, Screen.Notices)
    val mapDark = when (s.saved.mapLook) { "light" -> false; "dark", "satellite" -> true; else -> sr.dark }
    val statusDark = if (covered) sr.dark else mapDark
    LaunchedEffect(statusDark) {
        (context as? ComponentActivity)?.enableEdgeToEdge(
            statusBarStyle = if (statusDark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val collapsedDp = minOf(98.dp + navBarBottom, maxHeight * 0.45f)
        val expandedDp = maxOf(collapsedDp, when (baseScreen) {
            is Screen.PlaceView -> 190.dp + navBarBottom
            is Screen.PickOnMap -> 196.dp + navBarBottom
            else -> maxHeight * 0.82f
        })
        val halfDp = when (baseScreen) {
            is Screen.PlaceView -> 190.dp + navBarBottom
            is Screen.PickOnMap -> 196.dp + navBarBottom
            Screen.Home -> maxHeight * 0.46f
            else -> maxHeight * 0.5f
        }.coerceIn(collapsedDp, expandedDp)
        val collapsedPx = with(density) { collapsedDp.toPx() }
        val halfPx = with(density) { halfDp.toPx() }
        val expandedPx = with(density) { expandedDp.toPx() }

        val scope = rememberCoroutineScope()
        var rawHeightPx by remember { mutableFloatStateOf(halfPx) }
        var settledBottomDp by remember { mutableStateOf(halfDp) }
        var settleJob by remember { mutableStateOf<Job?>(null) }
        fun syncSettled() {
            settledBottomDp = minOf(with(density) { rawHeightPx.coerceIn(collapsedPx, expandedPx).toDp() }, halfDp)
        }
        fun animateTo(target: Float) {
            val clamped = target.coerceIn(collapsedPx, expandedPx)
            settledBottomDp = minOf(with(density) { clamped.toDp() }, halfDp)
            settleJob?.cancel()
            settleJob = scope.launch {
                animate(rawHeightPx, clamped, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { v, _ ->
                    rawHeightPx = v
                }
            }
        }
        fun settle(velocityY: Float = 0f) {
            val detents = listOf(collapsedPx, halfPx, expandedPx).distinct().sorted()
            val current = rawHeightPx.coerceIn(collapsedPx, expandedPx)
            val target = when {
                velocityY > 500f -> detents.lastOrNull { it < current - 8f } ?: detents.first()
                velocityY < -500f -> detents.firstOrNull { it > current + 8f } ?: detents.last()
                else -> detents.minByOrNull { kotlin.math.abs(it - current) } ?: halfPx
            }
            animateTo(target)
        }
        LaunchedEffect(sheetKey) {
            animateTo(halfPx)
        }
        LaunchedEffect(collapsedPx, expandedPx) {
            rawHeightPx = rawHeightPx.coerceIn(collapsedPx, expandedPx)
            syncSettled()
        }
        val sheetHeightDp = with(density) { rawHeightPx.coerceIn(collapsedPx, expandedPx).toDp() }
        val mapBottomDp = minOf(sheetHeightDp, halfDp)

        val nestedScroll = remember(collapsedPx, expandedPx, halfPx) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput) return Offset.Zero
                    val delta = available.y
                    if (delta < 0f && rawHeightPx < expandedPx - 0.5f) {
                        settleJob?.cancel()
                        val next = (rawHeightPx - delta).coerceAtMost(expandedPx)
                        val consumedY = rawHeightPx - next
                        rawHeightPx = next
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput) return Offset.Zero
                    val delta = available.y
                    if (delta > 0f && rawHeightPx > collapsedPx + 0.5f) {
                        settleJob?.cancel()
                        val next = (rawHeightPx - delta).coerceAtLeast(collapsedPx)
                        val consumedY = rawHeightPx - next
                        rawHeightPx = next
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }
                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (rawHeightPx > collapsedPx + 1f && rawHeightPx < expandedPx - 1f) {
                        settle(available.y)
                        return available
                    }
                    syncSettled()
                    return Velocity.Zero
                }
                override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    if ((rawHeightPx > collapsedPx + 1f && rawHeightPx < expandedPx - 1f) || (available.y > 600f && rawHeightPx > collapsedPx + 1f)) {
                        settle(available.y)
                    } else {
                        syncSettled()
                    }
                    return Velocity.Zero
                }
            }
        }

        // Tam sayfa açıkken ekran okuyucu alttaki haritayı ve ana ekranı okumasın.
        Box(Modifier.fillMaxSize().then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
            TransitMap(s, locate, settledBottomDp, { vm.push(Screen.Stop(it)) }, { id -> if (id != null || vm.state.value.follow != null) vm.follow(id) }, vm::mapLongPress, Modifier.fillMaxSize(), vm.offline, vm::shops, { vm.push(Screen.PlaceView(it)) }, onCenterIdle = vm::updatePickCenter)
            if (s.screen is Screen.PickOnMap) {
                Box(Modifier.fillMaxSize().padding(bottom = mapBottomDp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(10.dp).background(androidx.compose.ui.graphics.Color.White, CircleShape), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(6.dp).background(sr.coral, CircleShape))
                    }
                    Glyph(R.drawable.ic_place, null, Modifier.size(44.dp).offset(y = (-20).dp), tint = sr.coral)
                }
            }
            Row(Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val pickScreen = s.screen as? Screen.PickOnMap
                if (s.screen == Screen.Home) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        Surface({ vm.push(Screen.Cities) }, shape = CircleShape, color = sr.surface, contentColor = sr.ink, shadowElevation = 3.dp) {
                            Row(Modifier.heightIn(min = 48.dp).padding(start = 18.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(s.city?.name ?: "Şehir seç", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                                Glyph(R.drawable.ic_expand_more, "Şehri değiştir", Modifier.padding(start = 2.dp))
                            }
                        }
                    }
                } else {
                    RoundButton(R.drawable.ic_arrow_back, "Geri") { vm.back() }
                    if (pickScreen != null) {
                        val label = when (pickScreen.target) {
                            Target.HOME -> "Evini haritada seç"
                            Target.WORK -> "İşini haritada seç"
                            Target.FROM -> "Başlangıcı seç"
                            Target.TO -> "Varışı seç"
                            Target.ANY -> "Haritadan seç"
                        }
                        Surface(shape = CircleShape, color = sr.surface, contentColor = sr.ink, shadowElevation = 3.dp) {
                            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(label, style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                }
                if (pickScreen == null) {
                    if (journey != null) {
                        val activeVoice = s.saved.voice && (headphonesConnected || speakerMode)
                        RoundButton(
                            if (activeVoice) R.drawable.ic_volume_up else R.drawable.ic_volume_off,
                            if (activeVoice) "Sesli yönlendirmeyi kapat" else "Sesli yönlendirmeyi aç",
                            tint = if (activeVoice) sr.cobalt else sr.muted,
                        ) {
                            if (headphonesConnected) {
                                val next = !s.saved.voice
                                vm.setVoice(next)
                                if (!next) JourneyService.setSpeaker(false)
                            } else if (activeVoice) {
                                JourneyService.setSpeaker(false)
                                vm.say("Hoparlör kapatıldı. Kulaklık takılınca sesli sürer.")
                            } else {
                                if (!s.saved.voice) vm.setVoice(true)
                                JourneyService.setSpeaker(true)
                                vm.say("Hoparlörden sesli yönlendirme açıldı.")
                            }
                        }
                    }
                    Surface({ vm.push(Screen.Search(Target.ANY)) }, shape = CircleShape, color = sr.surface, contentColor = sr.ink, shadowElevation = 3.dp) {
                        Row(Modifier.heightIn(min = 48.dp).padding(start = 14.dp, end = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(R.drawable.ic_search, null)
                            Text("Hat, durak", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    if (s.screen == Screen.Home) RoundButton(R.drawable.ic_settings, "Ayarlar") { vm.push(Screen.Settings) }
                }
            }
            Row(
                Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = mapBottomDp + 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundButton(
                    R.drawable.ic_layers,
                    "Harita görünümü",
                    tint = if (s.saved.mapLook != "auto") sr.cobalt else sr.ink,
                ) { pickingLook = true }
                val speed = s.speedKmh
                if (speed != null && speed > 0) {
                    Surface(
                        Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = sr.surface,
                        shadowElevation = 3.dp,
                        border = if (sr.dark) BorderStroke(1.dp, sr.line) else null,
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("$speed", fontFamily = Narrow, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, color = sr.ink)
                            Text(" km/sa", Modifier.padding(top = 3.dp), style = MaterialTheme.typography.labelSmall, color = sr.muted)
                        }
                    }
                }
            }
            RoundButton(R.drawable.ic_my_location, "Konumuma git", Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = mapBottomDp + 12.dp), if (s.me != null) sr.cobalt else sr.muted) {
                if (s.me != null && need == null) locate++ else askLocation()
            }
            Surface(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(sheetHeightDp).nestedScroll(nestedScroll),
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                color = sr.surface,
                contentColor = sr.ink,
                shadowElevation = 12.dp,
            ) {
                Column(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxWidth()
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState { delta ->
                                    settleJob?.cancel()
                                    rawHeightPx = (rawHeightPx - delta).coerceIn(collapsedPx, expandedPx)
                                },
                                onDragStopped = { velocity -> settle(velocity) },
                            )
                            .clickable { animateTo(if (rawHeightPx > (collapsedPx + halfPx) / 2f) collapsedPx else halfPx) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(38.dp, 4.dp).background(sr.line, CircleShape))
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (val screen = baseScreen) {
                            is Screen.Stop -> StopSheet(s, vm)
                            is Screen.Line -> LineSheet(s, vm)
                            is Screen.PlaceView -> PlaceSheet(screen.place, vm)
                            is Screen.PickOnMap -> PickOnMapSheet(screen.target, s, vm)
                            is Screen.RouteView -> RouteSheet(s, vm, journey, onStart = {
                                asksAlone = false
                                asking()
                                journeyPermission.launch(buildList {
                                    add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
                                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                                }.toTypedArray())
                            }, onStop = { JourneyService.stop(context) }, onRemind = { if (Build.VERSION.SDK_INT >= 33) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS) else remind() })
                            else -> HomeSheet(s, vm, need, askLocation, journey)
                        }
                    }
                }
            }
        }
        when (val screen = s.screen) {
            is Screen.Search -> key(screen.target) { SearchScreen(screen.target, s, vm) }
            Screen.Plan -> PlanScreen(s, vm, need, askLocation)
            Screen.Cities -> CitiesScreen(s, vm)
            Screen.Settings -> SettingsScreen(s, vm)
            Screen.Notices -> NoticesScreen(s, vm)
            else -> Unit
        }
        if (pickingLook) {
            AlertDialog(
                onDismissRequest = { pickingLook = false },
                title = { Text("Harita görünümü", style = MaterialTheme.typography.titleLarge) },
                confirmButton = { TextButton({ pickingLook = false }) { Text("Kapat") } },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("auto" to "Otomatik", "light" to "Açık", "dark" to "Koyu", "satellite" to "Uydu").forEach { (key, label) ->
                            Choice(label, s.saved.mapLook == key, Modifier.fillMaxWidth()) {
                                vm.setMapLook(key)
                                pickingLook = false
                            }
                        }
                    }
                },
            )
        }
        s.message?.takeIf { s.screen != Screen.Cities }?.let { Toast(it, if (s.retry) vm::start else null) { vm.say(null) } }
    }
}

@Composable
private fun BoxScope.Toast(text: String, onRetry: (() -> Unit)?, onClose: () -> Unit) {
    // Alttaki listeyi kapatıp kalmasın; okunacak kadar durur.
    if (onRetry == null) LaunchedEffect(text) { kotlinx.coroutines.delay(3_000L + 60L * text.length); onClose() }
    Row(
        Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(start = 12.dp, end = 12.dp, top = 64.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(sr.ink).padding(start = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f).padding(vertical = 14.dp), color = sr.surface, style = MaterialTheme.typography.bodyMedium)
        if (onRetry != null) Text("Tekrar dene", Modifier.clickable(onClick = onRetry).padding(16.dp, 14.dp), color = sr.surface, style = MaterialTheme.typography.labelLarge)
        else IconButton(onClose) { Glyph(R.drawable.ic_close, "Kapat", tint = sr.surface) }
    }
}
