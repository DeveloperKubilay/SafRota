package com.safrota.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import kotlin.math.roundToInt

enum class Target { ANY, FROM, TO, HOME, WORK }

sealed interface Screen {
    data object Home : Screen
    data class Search(val target: Target) : Screen
    data class PickOnMap(val target: Target) : Screen
    data class Stop(val id: String) : Screen
    /** [stop] ve [head]: hattın hangi yönünün açılacağını ve işaretlenecek durağı belirler. */
    data class Line(val id: String, val stop: String? = null, val head: String = "", val aboard: Boolean = false) : Screen
    data class PlaceView(val place: Place) : Screen
    data object Plan : Screen
    data class RouteView(val route: Route) : Screen
    data object Cities : Screen
    data object Settings : Screen
    data object Notices : Screen
}

data class Nearby(val stop: StopPlace, val meters: Double, val rows: List<BoardRow>? = null)
/** [from] boşken biniş durağı, doluyken iniş durağı seçiliyor. [aboard]: zaten araçta, kalkış beklenmez. */
data class RidePick(val from: Int?, val aboard: Boolean = false, val to: Int? = null)
data class SearchResult(val lines: List<LineBrief> = emptyList(), val stops: List<StopPlace> = emptyList())

data class UiState(
    val cities: List<City> = emptyList(),
    val city: City? = null,
    val cityLoading: Boolean = false,
    val stopsGeoJson: String? = null,
    val stops: List<StopPlace> = emptyList(),
    val lines: List<LineBrief> = emptyList(),
    val network: Network? = null,
    val notices: List<Notice> = emptyList(),
    /** Saatlerin hazırlandığı gün. */
    val made: java.time.LocalDate? = null,
    val stack: List<Screen> = listOf(Screen.Home),
    val stop: StopInfo? = null,
    val board: Board? = null,
    val boardAt: Long = 0,
    val line: LineDetail? = null,
    val dir: Int = 0,
    val times: Times? = null,
    val timesFailed: Boolean = false,
    val vehicles: Vehicles? = null,
    val liveFailed: Boolean = false,
    val trouble: String = "", // son hatanın kullanıcıya söylenecek nedeni
    val vehiclesAt: Long = 0,
    val follow: String? = null, // haritada izlenen araç
    val approach: Approach? = null, // durağıma gelen en yakın araç
    val ride: RidePick? = null, // hat ekranında yolculuk kuruluyor
    val loading: Boolean = false,
    val from: Place? = null, // null: bulunduğum yer
    val to: Place? = null,
    val time: String? = null, // null: şimdi
    val arriveBy: Boolean = false,
    val plan: Plan? = null,
    val planError: String? = null,
    val route: Route? = null,
    val me: LatLon? = null,
    val speedKmh: Int? = null,
    val nearby: List<Nearby> = emptyList(),
    val lessWalk: Boolean = false,
    val reminded: String? = null, // çıkış hatırlatması kurulan rotanın başlangıcı
    val aboard: List<Aboard> = emptyList(), // içinde olduğun sanılan hatlar
    val found: List<Place> = emptyList(),
    val query: String = "",
    val boards: Map<String, List<BoardRow>> = emptyMap(), // kaydedilen duraklar
    val finding: Boolean = false,
    val findFailed: Boolean = false,
    val pickCenter: LatLon? = null,
    val pickLabel: String = "",
    val pickBusy: Boolean = false,
    val saved: Saved = Saved(),
    val message: String? = null,
    val retry: Boolean = false,
) {
    val screen get() = stack.last()
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val api = api(app)
    private val store = Store(app)
    val locator = Locator(app)
    val offline = OfflineMaps(app)
    val updater = DataUpdater(app)
    private val _state = MutableStateFlow(UiState(reminded = Reminder.current(app), saved = store.read()))
    val state: StateFlow<UiState> = _state
    private var selection: Job? = null
    private var loadedLineScreen: Screen.Line? = null
    private var riding: Job? = null
    private var cityJob: Job? = null
    private var nearbyJob: Job? = null
    private var finder: Job? = null
    private var pickJob: Job? = null
    private var locating: Job? = null
    private val visibleFlow = MutableStateFlow(false)
    private var trail = emptyList<Fix>()
    private var noticing: Job? = null
    private var noticedAt = 0L
    private var quietUntil = 0L
    private var noticeGap = 30_000L
    private var boardsFor: Pair<Set<String>, Long> = emptySet<String>() to 0L
    private var nearbyFrom: Pair<LatLon, Long>? = null

    init {
        start()
    }

    fun start() {
        cityJob?.cancel()
        cityJob = viewModelScope.launch {
            _state.update { it.copy(message = null, retry = false) }
            updater.cleanTemp()
            val saved = _state.value.saved.city
            try { useCities(api.cities()) } catch (e: CancellationException) { throw e } catch (_: Exception) { _state.update { it.copy(message = "Veriler açılamadı. Tekrar dene.", retry = true) } }
            _state.value.city?.let { loadCity(it) }
            if (saved == null && _state.value.city == null && _state.value.screen == Screen.Home) push(Screen.Cities)
        }
    }

    private fun useCities(list: List<City>) = _state.update { s ->
        s.copy(cities = list, city = list.firstOrNull { it.id == s.saved.city })
    }

    private suspend fun loadCityData(city: City) {
        coroutineScope {
            val a = async { api.stops(city.id) }; val b = async { api.lines(city.id) }; val c = async { api.network(city.id) }; val d = async { api.made(city.id) }
            val stops = a.await(); val lines = b.await(); val net = c.await(); val made = d.await()
            _state.update { if (it.city?.id != city.id) it else it.copy(stopsGeoJson = stops.first, stops = stops.second, lines = lines, network = net, made = made) }
        }
    }

    private suspend fun loadCity(city: City) {
        _state.update { it.copy(cityLoading = true) }
        try {
            loadCityData(city)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(message = "${city.name} verileri açılamadı. Tekrar dene.", retry = true) }
        }
        _state.update { it.copy(cityLoading = false) }
        refreshNearby()
        viewModelScope.launch { offline.refreshDownloaded(city.id, _state.value.me) }
        viewModelScope.launch { if (updater.sync(city.id, force = false)) reloadAfterDataUpdate() }
        runCatching { api.notices(city.id) }.onSuccess { n -> _state.update { if (it.city?.id == city.id) it.copy(notices = n) else it } }
    }

    fun checkDataUpdates() {
        viewModelScope.launch {
            if (updater.sync(_state.value.city?.id, force = true)) reloadAfterDataUpdate()
        }
    }

    private suspend fun reloadAfterDataUpdate() {
        api.invalidate()
        squares.clear()
        runCatching { useCities(api.cities()) }
        val city = _state.value.city ?: return
        runCatching { loadCityData(city) }
        refreshNearby()
    }

    fun chooseCity(city: City) {
        if (city.id != _state.value.city?.id) {
            save { it.copy(city = city.id) }
            noticing?.cancel(); trail = emptyList()
            _state.update {
                it.copy(city = city, stopsGeoJson = null, stops = emptyList(), lines = emptyList(), network = null, notices = emptyList(), nearby = emptyList(), from = null, to = null, plan = null, route = null, aboard = emptyList())
            }
            cityJob?.cancel()
            cityJob = viewModelScope.launch { loadCity(city) }
        }
        goHome()
    }

    // ---- Gezinme ----

    fun push(s: Screen) {
        selection?.cancel()
        if (s is Screen.Search) finder?.cancel()
        if (s is Screen.PickOnMap) pickJob?.cancel()
        _state.update {
            it.copy(
                message = if (it.retry) it.message else null,
                stack = it.stack.filterNot { x -> (x is Screen.Search && x.target != Target.ANY) || x is Screen.PickOnMap || x == s } + s,
                query = if (s is Screen.Search) "" else it.query,
                found = if (s is Screen.Search) emptyList() else it.found,
                finding = if (s is Screen.Search) false else it.finding,
                findFailed = if (s is Screen.Search) false else it.findFailed,
                pickCenter = if (s is Screen.PickOnMap) null else it.pickCenter,
                pickLabel = if (s is Screen.PickOnMap) "" else it.pickLabel,
                pickBusy = if (s is Screen.PickOnMap) false else it.pickBusy,
            )
        }
        enter(s)
    }
    fun back(): Boolean {
        val s = _state.value
        if (s.stack.size <= 1) return false
        selection?.cancel()
        _state.update { it.copy(stack = it.stack.dropLast(1), message = null) }
        enter(_state.value.screen)
        return true
    }
    fun goHome() {
        selection?.cancel()
        _state.update { it.copy(stack = listOf(Screen.Home), message = null) }
        enter(Screen.Home)
    }

    private fun enter(s: Screen, force: Boolean = false) {
        if (s is Screen.Search && s.target == Target.ANY) return
        if (s !is Screen.Stop) _state.update { it.copy(stop = null, board = null) }
        if (s !is Screen.Line) { riding?.cancel(); loadedLineScreen = null; _state.update { it.copy(line = null, vehicles = null, times = null, timesFailed = false) } }
        _state.update { it.copy(route = (s as? Screen.RouteView)?.route) }
        _state.update { it.copy(liveFailed = false, loading = false) }
        when (s) {
            is Screen.Stop -> when {
                force || _state.value.stop?.id != s.id -> loadStop(s.id, keepExisting = false)
                selection?.isActive != true -> loadStop(s.id, keepExisting = _state.value.board != null)
            }
            is Screen.Line -> when {
                force || loadedLineScreen != s || _state.value.line?.id != s.id -> loadLine(s, keepExisting = false)
                selection?.isActive != true -> loadLine(s, keepExisting = true)
            }
            Screen.Home -> {
                // Yeni arama her zaman bulunduğun yerden ve şimdi başlar.
                _state.update { it.copy(from = null, to = null, time = null, arriveBy = false, plan = null, planError = null) }
                refreshNearby()
            }
            Screen.Plan -> _state.value.let { if (it.plan == null && it.planError == null && it.to != null) plan() }
            else -> Unit
        }
    }

    fun reload() { selection?.cancel(); enter(_state.value.screen, force = true) }

    // ---- Durak ve hat ----

    private fun loadStop(id: String, keepExisting: Boolean = false) {
        if (!keepExisting) {
            val place = _state.value.stops.firstOrNull { it.id == id }
            _state.update { it.copy(loading = true, board = null, stop = place?.let { p -> StopInfo(p.id, p.name, p.lat, p.lon, p.code, p.mode) }) }
        }
        selection = viewModelScope.launch {
            if (!keepExisting) launch { runCatching { api.stop(id) }.onSuccess { d -> _state.update { it.copy(stop = d) } } }
            poll(30_000) {
                try {
                    val b = api.board(id) { early -> if (_state.value.board == null) _state.update { it.copy(board = early, stop = early.stop, boardAt = System.currentTimeMillis(), loading = false) } }
                    _state.update { it.copy(board = b, stop = b.stop, boardAt = System.currentTimeMillis(), liveFailed = false) }
                } finally {
                    _state.update { if ((it.screen as? Screen.Stop)?.id == id) it.copy(loading = false) else it }
                }
            }
        }
    }

    private fun loadLine(screen: Screen.Line, keepExisting: Boolean = false) {
        val id = screen.id
        loadedLineScreen = screen
        val existingLine = if (keepExisting) _state.value.line?.takeIf { it.id == id } else null
        if (existingLine == null) {
            _state.update { it.copy(loading = true, line = null, vehicles = null, times = null, timesFailed = false, dir = 0, follow = null, approach = null, ride = null) }
        }
        selection = viewModelScope.launch {
            if (existingLine == null) {
                try {
                    val d = api.line(id)
                    fun has(i: Int) = screen.stop == null || d.dirs[i].stops.any { it.id == screen.stop }
                    val dir = d.dirs.indices.firstOrNull { d.dirs[it].head == screen.head && has(it) } ?: d.dirs.indices.firstOrNull { screen.stop != null && has(it) } ?: 0
                    _state.update { it.copy(line = d, dir = dir) }
                    if (screen.aboard) _state.update { it.copy(ride = RidePick(boarding(d, dir), true)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(trouble = "Hat verisi okunamadı.") }
                }
                _state.update { it.copy(loading = false) }
            }
            val l = _state.value.line ?: return@launch
            if (existingLine == null || _state.value.times == null) launch { loadTimes(l, _state.value.dir) }
            if (l.live) poll(20_000) {
                val v = api.vehicles(l).let { it.copy(vehicles = withDirections(l, it.vehicles, _state.value.vehicles?.vehicles.orEmpty())) }
                _state.update { it.copy(vehicles = v, vehiclesAt = System.currentTimeMillis() - v.ageMs, liveFailed = false) }
                findApproach()
            }
        }
    }

    private suspend fun loadTimes(l: LineDetail, dir: Int) {
        val t = runCatching { api.times(l.id, dir) }.getOrNull()
        _state.update { if (it.line?.id == l.id && it.dir == dir) it.copy(times = t, timesFailed = t == null) else it }
    }

    fun setDir(dir: Int) {
        val l = _state.value.line ?: return
        if (dir == _state.value.dir) return
        riding?.cancel()
        _state.update { it.copy(dir = dir, times = null, timesFailed = false, follow = null, approach = null, ride = it.ride?.let { r -> RidePick(boarding(l, dir), r.aboard) }) }
        viewModelScope.launch { loadTimes(l, dir) }
        viewModelScope.launch { findApproach() }
    }

    private suspend fun findApproach() {
        val s = _state.value
        val d = s.line?.dirs?.getOrNull(s.dir) ?: return
        val a = withContext(Dispatchers.Default) { approaching(d, s.dir, s.vehicles?.vehicles.orEmpty(), s.me, (s.screen as? Screen.Line)?.stop, s.follow) }
        _state.update { if (it.line?.id == s.line.id && it.dir == s.dir && it.follow == s.follow) it.copy(approach = a) else it }
    }

    /** Aracı haritada izler; [id] boşsa bırakır. */
    fun follow(id: String?) {
        val s = _state.value
        val dir = s.vehicles?.vehicles?.firstOrNull { it.id == id }?.dir?.let { if (it == "G") 0 else 1 }
        if (dir != null && dir != s.dir && s.line?.dirs?.size == 2) setDir(dir)
        _state.update { it.copy(follow = id) }
        viewModelScope.launch { findApproach() }
    }

    // ---- Konum ve yakındaki duraklar ----

    fun startLocating(force: Boolean = false) {
        if (!locator.allowed()) return
        if (!force && locating?.isActive == true) return
        locating?.cancel()
        locating = viewModelScope.launch {
            locator.updates(3_000).collect { l ->
                val old = _state.value.me
                val kmh = when {
                    l.hasSpeed() && l.accuracy <= 60f -> (l.speed * 3.6f).roundToInt().let { if (it < 2) 0 else it }
                    l.hasSpeed() && l.speed < 0.55f -> 0
                    else -> _state.value.speedKmh
                }
                _state.update { it.copy(me = LatLon(l.latitude, l.longitude), speedKmh = kmh) }
                if (l.accuracy <= 50) trail = extend(trail, Fix(l.latitude, l.longitude, System.currentTimeMillis()))
                noticeRide()
                if (_state.value.vehicles != null) findApproach()
                val last = nearbyFrom
                if (last == null || meters(last.first.lat, last.first.lon, l.latitude, l.longitude).let { it > 1000 || it > 60 && System.currentTimeMillis() - last.second > 20_000 }) refreshNearby()
                val s = _state.value
                if (old == null && s.screen == Screen.Plan && s.from == null && s.plan == null) plan()
            }
        }
    }

    /** Uygulama açıkken hareketimden otobüste olduğumu anlar. Konumum gönderilmez; yalnız önümdeki durakların ve hatların canlı bilgisi sorulur. */
    private fun noticeRide() {
        val now = System.currentTimeMillis()
        val s = _state.value
        if (JourneyService.current.value != null) { if (s.aboard.isNotEmpty()) _state.update { it.copy(aboard = emptyList()) }; return }
        if (s.screen != Screen.Home || now < quietUntil || now - noticedAt < noticeGap || noticing?.isActive == true) return
        if (!carried(trail)) { if (s.aboard.isNotEmpty() && now - noticedAt > 120_000) _state.update { it.copy(aboard = emptyList()) }; return }
        noticedAt = now
        val path = trail
        noticing = viewModelScope.launch(Dispatchers.Default) {
            try {
                val behind = passed(path, s.stops)
                val names = HashMap<String, MutableSet<String>>(); val brief = HashMap<String, LineBrief>()
                for (p in (behind.takeLast(5) + behind.take(2)).distinct()) for (l in api.stop(p.id).lines) { brief[l.id] = l; names.getOrPut(l.id) { HashSet() } += p.name }
                val live = s.city?.live == true
                // Yolum hattın çizgisine uyuyor mu: telefonda, önbellekteki hat bilgisiyle bakılır.
                val fit = brief.values.filter { names[it.id]!!.size >= if (it.mode != "bus" || live) 2 else 3 }.sortedByDescending { names[it.id]!!.size }.take(16)
                    .map { api.line(it.id) }.mapNotNull { l -> fits(l, path)?.let { l to it } }
                // Aynı yoldan çok hat geçer; hangisinin yanımda olduğu sıradaki durağın panosundan bellidir.
                val coming = fit.filter { it.first.live }.mapNotNull { (l, d) -> nextStop(l.dirs[d], path.last())?.id }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3)
                    .flatMap { api.board(it.key, fit.map { f -> f.first.short }.toSet()).rows }.filter { it.source == "live" && (it.minutes ?: 9) <= 3 }.mapNotNull { it.lineId }.toSet()
                val hits = fit.map { it.first }.filter { !it.live || it.id in coming }.take(5).mapNotNull { l ->
                    aboard(l, path, if (l.live) api.vehicles(l, spare = true).takeIf { !it.stale }?.vehicles else null, System.currentTimeMillis())
                }.sortedBy { it.gap ?: 1e9 }.take(3)
                // Arabadaki kişi için sürekli sorulmaz: sonuç çıkmadıkça ara 30 sn, 1, 2, 4 dakikaya uzar.
                noticeGap = if (hits.isNotEmpty()) 30_000 else minOf(240_000, noticeGap * 2)
                val now2 = System.currentTimeMillis()
                _state.update { if (now2 < quietUntil || it.city?.id != s.city?.id) it else it.copy(aboard = hits) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { /* bağlantı yoksa sonra yeniden bakılır */ }
        }
    }

    fun onBoard(a: Aboard) {
        noticing?.cancel()
        quietUntil = System.currentTimeMillis() + 5 * 60_000L
        _state.update { it.copy(aboard = emptyList()) }
        push(Screen.Line(a.line.id, head = a.line.dirs[a.dir].head, aboard = true))
    }
    fun notOnBoard() { noticing?.cancel(); quietUntil = System.currentTimeMillis() + 30 * 60_000L; _state.update { it.copy(aboard = emptyList()) } }

    fun refreshNearby() {
        nearbyJob?.cancel()
        nearbyJob = viewModelScope.launch {
            delay(300) // açılışta konum, şehir ve duraklar art arda gelir; tek sorguda birleşsin
            val saved = _state.value.let { s -> s.saved.stops.filter { it.city == s.city?.id }.take(3).map { it.id } }
            val me = _state.value.me
            val stops = _state.value.stops
            if (me != null) nearbyFrom = me to System.currentTimeMillis()
            val near = if (me == null) emptyList() else withContext(Dispatchers.Default) {
                stops.asSequence().map { it to meters(me.lat, me.lon, it.lat, it.lon) }.filter { it.second < 1200 }.sortedBy { it.second }
                    .take(6).map { Nearby(it.first, it.second) }.toList()
            }
            _state.update { s -> s.copy(nearby = near.map { n -> n.copy(rows = s.nearby.firstOrNull { it.stop.id == n.stop.id }?.rows) }) }
            val ids = (saved + near.take(4).map { it.stop.id }).distinct()
            if (ids.isEmpty()) return@launch
            val asked = ids.toSet()
            // Aynı duraklar az önce sorulduysa bekle.
            if (asked == boardsFor.first) delay((boardsFor.second + 30_000 - System.currentTimeMillis()).coerceIn(0, 30_000))
            poll(45_000) {
                if (_state.value.screen != Screen.Home) return@poll
                val rows = try { api.boards(ids) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyMap() }
                boardsFor = asked to if (rows.isEmpty()) 0L else System.currentTimeMillis()
                // Bağlantı yoksa eski dakikalar ekranda kalmaz.
                _state.update { s -> s.copy(boards = rows, nearby = s.nearby.map { it.copy(rows = rows[it.stop.id]) }) }
            }
        }
    }

    private val squares = LinkedHashMap<Pair<Int, Int>, List<Place>>()
    /** Haritada görünen 1 km'lik karenin dükkânları. */
    suspend fun shops(y: Int, x: Int): List<Place> = squares[y to x] ?: try {
        api.shops(y, x).also { squares[y to x] = it; if (squares.size > 60) squares.remove(squares.keys.first()) }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }

    /** Rotadaki aracın ve yerine binilebileceklerin durağa geliş saatleri; [since] öncesinde kalkanlar işe yaramaz. */
    suspend fun arrivals(l: Leg, since: String?, early: (Arrivals) -> Unit) = api.arrivals(l, since, early)

    fun setVisible(v: Boolean) {
        visibleFlow.value = v
        if (v) startLocating() else { locating?.cancel(); locating = null }
    }

    // ---- Arama ----

    fun find(query: String, immediate: Boolean = false) {
        _state.update { it.copy(query = query) }
        finder?.cancel()
        if (query.trim().length < 2) { _state.update { it.copy(found = emptyList(), finding = false, findFailed = false) }; return }
        finder = viewModelScope.launch {
            _state.update { it.copy(finding = true, findFailed = false) }
            if (!immediate) delay(350)
            val trimmed = query.trim()
            val near = _state.value.me?.takeIf { inCity(it) } ?: _state.value.city?.center?.let { LatLon(it[0], it[1]) } ?: LatLon(39.0, 35.0)
            val remoteNear = LatLon(Math.round(near.lat * 100) / 100.0, Math.round(near.lon * 100) / 100.0)
            val bounds = _state.value.city?.bounds?.takeIf { it.size == 4 } ?: offline.provinceAt(near)?.bounds?.takeIf { it.size == 4 }
            val cityName = _state.value.city?.takeIf { it.id != "tcdd" }?.name ?: offline.provinceAt(near)?.name
            val cityId = _state.value.city?.id.orEmpty()
            val local = try {
                api.searchLocal(cityId, trimmed, near)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(findFailed = true, trouble = "Yer verisi okunamadı.", finding = false) }
                return@launch
            }
            val needOnline = local.isEmpty() || shouldSearchOnline(trimmed)
            _state.update { it.copy(found = local, finding = needOnline) }
            if (!needOnline) return@launch
            val remote = try {
                api.searchOnline(trimmed, remoteNear, bounds, cityName, local)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            _state.update { it.copy(found = mergeSearchResults(trimmed, remote, local, near), finding = false) }
        }
    }

    fun updatePickCenter(lat: Double, lon: Double) {
        val c = LatLon(lat, lon)
        _state.update { it.copy(pickCenter = c, pickBusy = true) }
        pickJob?.cancel()
        pickJob = viewModelScope.launch {
            delay(220)
            val online = (_state.value.screen as? Screen.PickOnMap)?.target !in setOf(Target.HOME, Target.WORK)
            val label = try {
                api.name(_state.value.city?.id.orEmpty(), lat, lon, online = online)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }.orEmpty()
            _state.update { if (it.pickCenter == c) it.copy(pickLabel = label, pickBusy = false) else it }
        }
    }

    fun confirmMapPick(target: Target) {
        val s = _state.value
        val c = s.pickCenter ?: s.me ?: s.city?.center?.let { LatLon(it[0], it[1]) } ?: return
        val fallback = when (target) {
            Target.HOME -> "Seçtiğin ev konumu"
            Target.WORK -> "Seçtiğin iş konumu"
            else -> "Seçilen nokta"
        }
        val resolvedLabel = s.pickLabel.takeUnless { s.pickBusy }.orEmpty()
        val p = Place(resolvedLabel.ifBlank { fallback }, c.lat, c.lon, "pin")
        pick(target, p)
        if (resolvedLabel.isBlank() && (target == Target.HOME || target == Target.WORK)) {
            val home = target == Target.HOME
            viewModelScope.launch {
                val named = p.copy(name = runCatching { api.name(_state.value.city?.id.orEmpty(), c.lat, c.lon, online = false) }.getOrNull() ?: return@launch)
                save { if (home && it.home == p) it.copy(home = named) else if (!home && it.work == p) it.copy(work = named) else it }
            }
        }
    }

    private fun inCity(p: LatLon) = _state.value.city?.center?.let { meters(p.lat, p.lon, it[0], it[1]) < 80_000 } ?: true

    /** Önce hatlar, sonra duraklar. Türkçe harf farkı gözetilmez. */
    suspend fun search(query: String): SearchResult = withContext(Dispatchers.Default) {
        val q = fold(query.trim())
        if (q.isEmpty()) return@withContext SearchResult()
        val s = _state.value
        val words = q.split(' ')
        val lines = s.lines.asSequence().mapNotNull { l ->
            val short = fold(l.short); val long = fold(l.long)
            val rank = when { short == q -> 0; short.startsWith(q) -> 1; words.all { it in long || it in short } -> 2; else -> return@mapNotNull null }
            Triple(rank, short.length, l)
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }.take(8).toList()
        val center = s.me ?: s.city?.center?.let { LatLon(it[0], it[1]) }
        val stops = s.stops.asSequence().filter { p -> p.code == q || words.all { it in p.key } }
            .sortedWith(compareBy({ !it.key.startsWith(q) }, { if (it.mode == "bus") 1 else 0 }, { p -> center?.let { meters(it.lat, it.lon, p.lat, p.lon) } ?: 0.0 }))
            .distinctBy { it.key to it.mode }.take(8).toList()
        SearchResult(lines, stops)
    }

    fun useMyLocation(target: Target = Target.FROM) {
        if (target == Target.HOME || target == Target.WORK) {
            val me = _state.value.me ?: return
            val home = target == Target.HOME
            val p = Place(if (home) "Seçtiğin ev konumu" else "Seçtiğin iş konumu", me.lat, me.lon, "pin")
            save { if (home) it.copy(home = p) else it.copy(work = p) }
            back()
            // Adres sonradan gelir; kullanıcı bu arada başka yer seçtiyse dokunulmaz. Ev/İş GPS koordinatı ağa gönderilmez.
            viewModelScope.launch {
                val named = p.copy(name = runCatching { api.name(_state.value.city?.id.orEmpty(), me.lat, me.lon, online = false) }.getOrNull() ?: return@launch)
                save { if (home && it.home == p) it.copy(home = named) else if (!home && it.work == p) it.copy(work = named) else it }
            }
            return
        }
        _state.update { it.copy(from = null) }
        if (_state.value.to != null) plan() else push(Screen.Search(Target.TO))
    }

    fun pick(target: Target, place: Place) {
        remember(place)
        when (target) {
            Target.HOME -> { save { it.copy(home = place) }; back() }
            Target.WORK -> { save { it.copy(work = place) }; back() }
            Target.FROM -> { _state.update { it.copy(from = place) }; if (_state.value.to != null) plan() else push(Screen.Search(Target.TO)) }
            Target.TO -> goTo(place)
            Target.ANY -> push(Screen.PlaceView(place))
        }
    }

    private fun remember(p: Place) = save { s -> s.copy(recents = (listOf(p) + s.recents.filterNot { it.name == p.name && it.area == p.area }).take(8)) }

    fun mapLongPress(lat: Double, lon: Double) {
        val p = Place("Seçilen nokta", lat, lon, "pin")
        push(Screen.PlaceView(p))
        viewModelScope.launch {
            val name = runCatching { api.name(_state.value.city?.id.orEmpty(), lat, lon) }.getOrNull() ?: return@launch
            _state.update { s -> s.copy(stack = s.stack.map { if (it is Screen.PlaceView && it.place == p) Screen.PlaceView(p.copy(name = name)) else it }) }
        }
    }

    // ---- Rota ----

    fun goTo(place: Place) {
        if (place.kind != "me") save { s ->
            val old = s.visits.firstOrNull { meters(it.place.lat, it.place.lon, place.lat, place.lon) < 120 }
            s.copy(visits = (listOf(Visit(old?.place ?: place, (old?.count ?: 0) + 1)) + (s.visits - setOfNotNull(old))).take(40))
        }
        _state.update { it.copy(to = place) }; plan()
    }
    fun forgetVisit(place: Place) = save { s -> s.copy(visits = s.visits.filterNot { it.place == place }) }
    fun startFrom(place: Place) {
        val current = _state.value
        val keepTo = current.screen == Screen.Plan && current.to != null && current.to != place
        _state.update { it.copy(from = place, to = if (keepTo) it.to else null, plan = null, planError = null) }
        if (keepTo) plan() else push(Screen.Search(Target.TO))
    }
    fun swap() {
        if (_state.value.to == null || (_state.value.from == null && _state.value.me == null)) return
        _state.update { s -> s.copy(from = s.to, to = s.from ?: s.me?.let { Place("Bulunduğun yer", it.lat, it.lon, "me") }) }
        plan()
    }
    fun setLessWalk(on: Boolean) { _state.update { it.copy(lessWalk = on) }; if (_state.value.to != null) plan() }
    fun remind(r: Route) {
        Reminder.set(getApplication(), r)
        _state.update { it.copy(reminded = r.start) }
        say(if (Reminder.exact(getApplication())) "Çıkmadan 10 dakika önce haber vereceğiz." else "Çıkmadan 5-15 dakika önce haber vereceğiz.")
    }
    fun cancelReminder() { Reminder.cancel(getApplication()); _state.update { it.copy(reminded = null) } }
    fun setTime(iso: String?, arriveBy: Boolean) { _state.update { it.copy(time = iso, arriveBy = arriveBy) }; plan() }

    fun plan() {
        _state.update { it.copy(plan = null, planError = null) }
        if (_state.value.screen != Screen.Plan) { push(Screen.Plan); if (_state.value.to != null) return }
        selection?.cancel()
        // Seçilen saat geçtiyse ekranda da "şimdi"ye dön.
        if (_state.value.time?.let { Instant.parse(it).isBefore(Instant.now().minusSeconds(1800)) } == true) _state.update { it.copy(time = null, arriveBy = false) }
        val s = _state.value
        val to = s.to ?: return
        val from = s.from ?: s.me?.let { Place("Bulunduğun yer", it.lat, it.lon, "me") }
        _state.update { it.copy(plan = null, planError = null, loading = from != null) }
        if (from == null) return
        selection = viewModelScope.launch {
            try {
                val by = s.arriveBy && s.time != null
                val city = s.city?.id.orEmpty()
                var p = api.plan(city, from, to, s.time, by, if (s.lessWalk) 500 else null)
                if (s.lessWalk && p.routes.isEmpty()) { p = api.plan(city, from, to, s.time, by); if (p.routes.isNotEmpty()) say("Az yürüyerek gidilemiyor; bütün seçenekler gösteriliyor.") }
                _state.update { it.copy(plan = p) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(planError = "Rota hesaplanamadı.") }
            }
            _state.update { it.copy(loading = false) }
        }
    }

    fun openRoute(r: Route) {
        push(Screen.RouteView(r))
        if (r.legs.any { !it.isRide && it.shape.points.isEmpty() }) viewModelScope.launch {
            val w = api.walks(r)
            _state.update { s ->
                if (s.route === r) s.copy(
                    route = w,
                    stack = s.stack.map { if (it is Screen.RouteView && it.route === r) Screen.RouteView(w) else it },
                ) else s
            }
        }
    }

    // ---- Hat ekranından yolculuk ----

    /** Binilecek durak: açtığım durak, yoksa bana en yakın olan. Uzaktaysam kullanıcı seçer. */
    private fun boarding(l: LineDetail, dir: Int): Int? {
        val s = _state.value
        val stops = l.dirs.getOrNull(dir)?.stops ?: return null
        val opened = (s.screen as? Screen.Line)?.stop?.let { id -> stops.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        val i = opened ?: s.me?.let { me -> stops.indices.minByOrNull { meters(me.lat, me.lon, stops[it].lat, stops[it].lon) }?.takeIf { meters(me.lat, me.lon, stops[it].lat, stops[it].lon) < 1_500 } }
        return i?.takeIf { it < stops.lastIndex }
    }

    fun pickRide(open: Boolean) {
        riding?.cancel()
        val s = _state.value; val l = s.line ?: return
        if (!open) { _state.update { it.copy(ride = null) }; return }
        val here = boarding(l, s.dir)
        val other = if (here == null && l.dirs.size == 2) boarding(l, 1 - s.dir) else null
        // Bulunduğum yer bu yönün son durağıysa ancak ters yöne binilir.
        if (other != null) setDir(1 - s.dir)
        _state.update { it.copy(ride = RidePick(here ?: other)) }
    }
    fun changeBoarding() { riding?.cancel(); _state.update { it.copy(ride = RidePick(null, it.ride?.aboard == true)) } }

    fun pickRideStop(index: Int) {
        val s = _state.value; val l = s.line ?: return
        val stops = l.dirs.getOrNull(s.dir)?.stops ?: return
        val from = s.ride?.from
        when {
            from == null -> if (index == stops.lastIndex) say(if (l.dirs.size > 1) "Burası son durak. Buradan binmek için ters yönü seç." else "Burası son durak.") else _state.update { it.copy(ride = RidePick(index, s.ride?.aboard == true)) }
            index > from -> ride(l, s.dir, from, index)
            index < from -> {
                val back = l.dirs.getOrNull(1 - s.dir)?.stops.orEmpty()
                fun match(x: StopRef) = back.indices.minByOrNull { meters(x.lat, x.lon, back[it].lat, back[it].lon) }?.takeIf { meters(x.lat, x.lon, back[it].lat, back[it].lon) < 400 }
                val a = match(stops[from]); val b = match(stops[index])
                if (a != null && b != null && a < b) { setDir(1 - s.dir); ride(l, 1 - s.dir, a, b) }
                else say("${stops[index].name} bindiğin duraktan önce geliyor. Biniş durağını değiştir ya da ters yönü seç.")
            }
        }
    }

    private fun ride(l: LineDetail, dir: Int, from: Int, to: Int) {
        val d = l.dirs[dir]
        riding?.cancel()
        _state.update { it.copy(ride = it.ride?.copy(from = from, to = to)) }
        riding = viewModelScope.launch {
            // Binilecek duraktan sıradaki kalkış; öğrenilemezse şimdiden başlar.
            val now = System.currentTimeMillis()
            val row = if (_state.value.ride?.aboard == true) null else {
                // Başlamış ağ isteği yarıda kesilemez; ayrı işte bırakılır, 4 saniyeden çok beklenmez.
                val ask = viewModelScope.async { runCatching { api.board(d.stops[from].id) }.getOrNull() }
                withTimeoutOrNull(4_000) { ask.await() }
            }?.rows?.firstOrNull { it.lineId == l.id && (it.head == d.head || l.dirs.size == 1) }
            val at = row?.minutes?.let { now + it * 60_000L } ?: row?.at?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: now
            if (_state.value.line?.id == l.id && _state.value.dir == dir && _state.value.ride != null) openRoute(rideOn(l, d, from, to, maxOf(now, at)).copy(aboard = _state.value.ride?.aboard == true))
        }
    }

    // ---- Kaydedilenler ----

    private fun save(change: (Saved) -> Saved) {
        _state.update { it.copy(saved = change(it.saved)) }
        store.write(_state.value.saved)
    }
    fun toggleStop(s: StopInfo) = save { v ->
        if (v.stops.any { it.id == s.id }) v.copy(stops = v.stops.filterNot { it.id == s.id })
        else v.copy(stops = v.stops + SavedStop(s.id, s.name, _state.value.city?.id ?: "", s.lat, s.lon, s.mode))
    }
    fun toggleLine(l: LineDetail) = save { v ->
        if (v.lines.any { it.line.id == l.id }) v.copy(lines = v.lines.filterNot { it.line.id == l.id })
        else v.copy(lines = v.lines + SavedLine(LineBrief(l.id, l.short, l.long, l.mode, l.color, l.approx, l.noSchedule), _state.value.city?.id ?: ""))
    }
    fun forget(t: Target) { save { if (t == Target.HOME) it.copy(home = null) else it.copy(work = null) } }
    fun setVoice(on: Boolean) = save { it.copy(voice = on) }
    fun setVoiceHeadphonesOnly(on: Boolean) = save { it.copy(voiceHeadphonesOnly = on) }
    fun setMapLook(look: String) = save { it.copy(mapLook = look) }
    fun download(provinceId: String) { viewModelScope.launch { offline.download(provinceId) } }
    fun cancelOffline(id: String) = offline.cancelDownload(id)
    fun deleteOffline(id: String) = offline.delete(id)
    fun clearPlaces() = save { it.copy(home = null, work = null, recents = emptyList(), visits = emptyList()) }

    override fun onCleared() {
        offline.close()
        super.onCleared()
    }

    fun say(text: String?) = _state.update { it.copy(message = text, retry = false) }

    // Ekran kapalıyken sorgu ve boş döngü çalıştırılmaz: pil ve belediye sunucusu yorulmaz.
    private suspend fun poll(everyMs: Long, block: suspend () -> Unit) {
        while (true) {
            if (!visibleFlow.value) visibleFlow.first { it }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(liveFailed = true, trouble = reason(e)) }
            }
            delay(everyMs)
        }
    }
}
