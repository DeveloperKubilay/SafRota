package com.safrota.app

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.ref.SoftReference
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt

@Serializable private data class StopGeometry(val coordinates: List<Double>)
@Serializable private data class StopProps(val id: String, val name: String, val mode: String = "bus", val code: String = "")
@Serializable private data class StopFeature(val geometry: StopGeometry, val properties: StopProps)
@Serializable private data class Stops(val features: List<StopFeature>)

/** Ekrana yazılacak neden: internet varken "internetini kontrol et" denmez. */
fun reason(e: Throwable): String = when (e) {
    is java.net.UnknownHostException, is java.net.NoRouteToHostException -> "İnternet bağlantını kontrol et."
    is java.net.SocketTimeoutException -> "Belediyenin servisi geç yanıt verdi."
    else -> "Belediyenin servisi yanıt vermedi."
}

fun api(context: Context): Api = Api.shared ?: synchronized(Api) {
    val app = context.applicationContext
    Api.shared ?: Api(
        open = { name ->
            val local = File(app.filesDir, "cep/$name")
            (if (local.isFile) runCatching { local.inputStream() }.getOrNull() else null)
                ?: runCatching { app.assets.open("cep/$name") }.getOrNull()
        },
        geocode = { q, near, bounds, cityName -> geocodeAddress(app, q, near, bounds, cityName) },
        reverseGeocode = { lat, lon -> systemReverseGeocode(app, lat, lon) },
    ).also { Api.shared = it }
}

/**
 * Uygulamanın veri katmanı. Saatler, duraklar, sokaklar ve yerler telefonda tutulur (önce filesDir/cep, yoksa APK içi);
 * güncellemeler GitHub'dan, harita karoları OpenFreeMap'ten, canlı otobüs ve duyurular ise doğrudan belediyelerden alınır.
 */
class Api(
    private val open: (String) -> InputStream?,
    private val iett: Iett = Iett.shared,
    private val izmir: Izmir = Izmir.shared,
    private val geocode: suspend (String, LatLon, List<Double>?, String?) -> List<Place> = { q, near, bounds, _ -> photonSearch(q, near, bounds) },
    private val reverseGeocode: suspend (Double, Double) -> String? = { _, _ -> null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val streets = Streets(open)
    private val places = Places(open)
    private var held: Pair<String, Local>? = null
    private val packs = HashMap<String, SoftReference<Map<String, String>>>()

    /** İndirilen güncel veri paketlerinin bellekteki eski kopyalarını temizler. */
    fun invalidate() {
        synchronized(this) { held = null }
        synchronized(packs) { packs.clear() }
        places.clear()
        streets.clear()
    }

    private fun read(name: String): String = (open("$name.z") ?: throw IOException("$name yok")).use { GZIPInputStream(it).bufferedReader().use { r -> r.readText() } }
    private suspend inline fun <reified T> load(name: String): T = withContext(Dispatchers.Default) { AppJson.decodeFromString<T>(read(name)) }

    suspend fun cities(): List<City> = load<Cities>("cities").cities
    suspend fun lines(city: String): List<LineBrief> = load<Lines>("${city}_lines").lines
    suspend fun network(city: String): Network = load("${city}_network")
    /** Haritaya verilecek ham GeoJSON ve aranabilir liste. */
    suspend fun stops(city: String): Pair<String, List<StopPlace>> = withContext(Dispatchers.Default) {
        val text = read("${city}_stops")
        text to AppJson.decodeFromString<Stops>(text).features.map { val p = it.properties; StopPlace(p.id, p.name, it.geometry.coordinates[1], it.geometry.coordinates[0], p.mode, p.code, fold(p.name)) }
    }

    suspend fun notices(city: String): List<Notice> = if (city == "istanbul") istanbulNotices(trips(city).cep.names.toList()) else emptyList()

    suspend fun line(id: String): LineDetail = withContext(Dispatchers.Default) {
        val city = cityOf(id)
        val pack = synchronized(packs) { packs[city]?.get() ?: read("${city}_pack").lineSequence().filter { it.startsWith("{\"id\":\"") }.associateBy { it.substring(7, it.indexOf('"', 7)) }.also { packs[city] = SoftReference(it) } }
        AppJson.decodeFromString<LineDetail>(pack[id] ?: throw IOException("hat yok: $id"))
    }

    /** Şehrin seferleri; bellekte tek şehir durur. */
    private suspend fun trips(city: String): Local = withContext(Dispatchers.IO) {
        synchronized(this@Api) { held?.takeIf { it.first == city }?.second ?: Local(Cep(open("$city.cep") ?: throw IOException("$city yok")), now).also { held = city to it } }
    }
    private suspend fun <T : Any> own(id: String, ask: suspend (Local) -> T?): T = trips(cityOf(id)).let { l -> withContext(Dispatchers.Default) { ask(l) } } ?: throw IOException("durak yok: $id")

    /** Saatlerin hazırlandığı gün. */
    suspend fun made(city: String): java.time.LocalDate = trips(city).cep.made

    suspend fun times(id: String, dir: Int): Times = own(id) { it.times(line(id), dir) }
    suspend fun stop(id: String): StopInfo = own(id) { it.stop(id) }

    suspend fun vehicles(l: LineDetail, spare: Boolean = false): Vehicles = when {
        l.id.startsWith("istanbul-iett") -> iett.vehicles(l.short, spare) ?: throw IOException("İETT yanıt vermedi")
        l.id.startsWith("izmir-otobus") -> izmir.vehicles(l.short)
        else -> Vehicles()
    }

    /** İzmir'in canlı satırları; servis yanıt vermezse null. */
    private suspend fun izmir(id: String): List<Izmir.Coming>? {
        if (!id.startsWith("izmir-otobus")) return null
        val code = own(id) { it.stop(id) }.code.orEmpty()
        if (code.isBlank()) return null
        return try { izmir.coming(code) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    /** [early]: tarife, canlı konum beklenirken hemen gösterilsin diye. [only]: yalnız bu hatların yeri sorulur. */
    suspend fun board(id: String, only: Set<String>? = null, early: (Board) -> Unit = {}): Board {
        val b = own(id) { it.board(id) }
        val ask = b.ask.filter { only == null || it in only }.take(4)
        if (id.startsWith("izmir-otobus")) { early(b.copy(live = "none")); return izmir(id)?.let { live -> own(id) { it.board(id, coming = live) } } ?: b }
        if (ask.isEmpty() || !id.startsWith("istanbul")) return b.copy(live = "none")
        early(b.copy(live = "none"))
        val buses = iett.fleet(ask, only != null).ifEmpty { return b }
        return own(id) { it.board(id, buses) }
    }

    /** Binilecek durağa geliş saatleri. */
    suspend fun arrivals(l: Leg, since: String?, early: (Arrivals) -> Unit = {}): Arrivals {
        val from = l.from.id.orEmpty(); val to = l.to.id.orEmpty(); val line = l.lineId.orEmpty(); val after = epoch(since)
        val a = own(from) { it.arrivals(from, to, line, after) }
        val ask = a.ask.take(3).ifEmpty { return a }
        if (from.startsWith("izmir-otobus")) { early(a.copy(live = "none")); return izmir(from)?.let { live -> own(from) { it.arrivals(from, to, line, after, coming = live) } } ?: a }
        if (!from.startsWith("istanbul")) return a.copy(live = "none")
        early(a.copy(live = "none"))
        val buses = iett.fleet(ask).ifEmpty { return a }
        return own(from) { it.arrivals(from, to, line, after, buses) }
    }

    /** Ana ekrandaki durakların ilk üçer kalkışı. */
    suspend fun boards(ids: List<String>): Map<String, List<BoardRow>> = ids.mapNotNull { id -> try { id to own(id) { it.board(id) }.rows.take(3) } catch (e: IOException) { null } }.toMap()

    suspend fun plan(city: String, from: Place, to: Place, time: String?, arriveBy: Boolean, walk: Int? = null): Plan = withContext(Dispatchers.Default) {
        val a = LatLon(from.lat, from.lon); val z = LatLon(to.lat, to.lon); val at = epoch(time) ?: now()
        val l = trips(city); val c = l.cep
        val limit = (walk ?: 1200).coerceIn(300, 2400)
        val (near, far) = coroutineScope {
            listOf(a, z).map { p -> async { streets.near(p, limit, c.ids.indices.filter { Math.abs(c.lat[it] - p.lat) < 0.03 && Math.abs(c.lon[it] - p.lon) < 0.04 }.map { StopRef(c.ids[it], c.names[it], c.lat[it], c.lon[it]) })?.ifEmpty { null } } }.awaitAll()
        }
        val foot = streets.walk(a, z, 2700 * PACE)
        val p = l.plan(a, z, at, arriveBy, walk, near, far, foot?.let { (it.first / PACE).roundToInt() })
        val shapeCache = HashMap<String, Encoded>()
        p.copy(routes = p.routes.map { drawn(it, shapeCache) }, walk = p.walk?.let { w -> if (foot == null) w else w.copy(legs = w.legs.map { it.copy(shape = encode(foot.second)) }) })
    }

    /** Araçların yolu, hattın haritadaki çizgisinden kesilir; alt varyantta sokak ağına oturtulur. */
    private suspend fun drawn(r: Route, cache: MutableMap<String, Encoded>) = r.copy(legs = r.legs.map { l ->
        if (!l.isRide || l.lineId == null) l
        else {
            val key = "${l.lineId}|${l.from.id}|${l.to.id}|${l.stops.size}"
            val cached = cache[key]
            val shape = cached ?: run {
                val detail = runCatching { line(l.lineId) }.getOrNull()
                val matched = detail?.let { d -> l.by(d)?.shape?.takeIf { it.points.isNotEmpty() } ?: sliceFromLineShape(l, d) }
                val snapped = matched ?: if (l.mode == "bus" && !metrobus(l.lineId)) snapBusToStreets(l) else null
                (snapped ?: encode((listOf(l.from) + l.stops + l.to).map { LatLon(it.lat, it.lon) })).also { cache[key] = it }
            }
            l.copy(shape = shape)
        }
    })

    private fun sliceFromLineShape(l: Leg, detail: LineDetail): Encoded? {
        val stops = listOf(l.from) + l.stops + l.to
        if (stops.size < 2) return null
        for (d in detail.dirs) {
            val pts = decode(d.shape)
            if (pts.size < 2) continue
            val track = Track(pts)
            var prev = 0.0
            var firstAlong = -1.0
            var lastAlong = -1.0
            var ok = true
            for ((idx, st) in stops.withIndex()) {
                val proj = track.project(st.lat, st.lon, if (idx == 0) 0.0 else prev + 1.0, early = 25.0)
                if (proj == null || proj.second > 100.0 || (idx > 0 && proj.first <= prev)) {
                    ok = false
                    break
                }
                if (idx == 0) firstAlong = proj.first
                lastAlong = proj.first
                prev = proj.first
            }
            if (ok && lastAlong > firstAlong) {
                val out = listOf(LatLon(l.from.lat, l.from.lon)) + track.between(firstAlong, lastAlong) + LatLon(l.to.lat, l.to.lon)
                return encode(out)
            }
        }
        return null
    }

    private suspend fun snapBusToStreets(l: Leg): Encoded? {
        val stops = listOf(l.from) + l.stops + l.to
        if (stops.size < 2) return null
        val out = ArrayList<LatLon>(stops.size * 4)
        var snappedAny = false
        for (i in 0 until stops.lastIndex) {
            if (!kotlin.coroutines.coroutineContext.isActive) throw CancellationException()
            val a = LatLon(stops[i].lat, stops[i].lon)
            val b = LatLon(stops[i + 1].lat, stops[i + 1].lon)
            val straight = meters(a.lat, a.lon, b.lat, b.lon)
            val seg = if (straight <= 2500.0) {
                val maxM = minOf(3000.0, maxOf(800.0, straight * 2.5))
                streets.walk(a, b, maxM)?.second?.takeIf { it.size >= 2 }
            } else null
            if (seg != null) {
                snappedAny = true
                for (pt in seg) if (out.isEmpty() || out.last() != pt) out.add(pt)
            } else {
                if (out.isEmpty() || out.last() != a) out.add(a)
                if (out.last() != b) out.add(b)
            }
        }
        return if (snappedAny && out.size >= 2) encode(out) else null
    }

    /** Yürüyüşlerin sokaktan çizgisi; yol yoksa düz çizgi kalır. */
    suspend fun walks(r: Route): Route = withContext(Dispatchers.Default) {
        r.copy(legs = r.legs.map { l ->
            if (l.isRide || l.shape.points.isNotEmpty()) l
            else streets.walk(LatLon(l.from.lat, l.from.lon), LatLon(l.to.lat, l.to.lon), 4000.0)?.let { l.copy(shape = encode(it.second)) } ?: l
        })
    }

    suspend fun searchLocal(city: String, q: String, near: LatLon): List<Place> = withContext(Dispatchers.Default) {
        places.search(q, near, trips(city).search(q, near))
    }

    suspend fun searchOnline(q: String, near: LatLon, bounds: List<Double>? = null, cityName: String? = null, local: List<Place> = emptyList()): List<Place> = withContext(Dispatchers.Default) {
        val expanded = expandAddressQueries(q, local)
        val (expResults, rawResults) = coroutineScope {
            val expJobs = expanded.map { eq ->
                async {
                    try { geocode(eq, near, bounds, cityName) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                }
            }
            val rawJob = async {
                try { geocode(q.trim(), near, bounds, cityName) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            }
            expJobs.awaitAll().flatten() to rawJob.await()
        }
        mergePlaces(expResults, rawResults, limit = 12)
    }

    suspend fun search(city: String, q: String, near: LatLon, bounds: List<Double>? = null, cityName: String? = null): List<Place> = withContext(Dispatchers.Default) {
        val local = searchLocal(city, q, near)
        if (local.isNotEmpty() && !shouldSearchOnline(q)) return@withContext local
        val remote = searchOnline(q, near, bounds, cityName, local)
        if (local.isEmpty()) return@withContext remote
        if (remote.isEmpty()) return@withContext local
        mergeSearchResults(q, remote, local, near)
    }
    /** Haritaya yaklaşınca görünen dükkânlar; [y] ve [x] derecenin yüzde biri. */
    suspend fun shops(y: Int, x: Int): List<Place> = withContext(Dispatchers.Default) { places.square(y, x) }
    suspend fun name(city: String, lat: Double, lon: Double, online: Boolean = true): String? = withContext(Dispatchers.Default) {
        val resolved = if (!online) null else try { reverseGeocode(lat, lon) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        resolved?.takeIf { it.isNotBlank() } ?: places.name(lat, lon) ?: trips(city).nearest(lat, lon)
    }

    companion object {
        @Volatile internal var shared: Api? = null
        /** "istanbul-iett_12", "istanbul-iett:bus:19F", "adana_3" -> şehir */
        private fun cityOf(id: String) = id.takeWhile { it in 'a'..'z' }
    }
}

private val ADDR_NO_PREFIX = Regex("\\b(?:no\\.?|numara)\\s*:?\\s*(?=\\d)", RegexOption.IGNORE_CASE)
private val ADDR_MAH_PREFIX = Regex("\\b(?:mah\\.?|mh\\.?|mahj\\.?|mahl\\.?)(?=\\s|$)", RegexOption.IGNORE_CASE)
private val ADDR_CAD_PREFIX = Regex("\\b(?:cad|cd)\\.?(?=\\s|$)", RegexOption.IGNORE_CASE)
private val ADDR_SOK_PREFIX = Regex("\\b(?:sok|sk)\\.?(?=\\s|$)", RegexOption.IGNORE_CASE)
private val ADDR_BLV_PREFIX = Regex("\\bblv\\.?(?=\\s|$)", RegexOption.IGNORE_CASE)
private val SLASH_HOUSE_NUM = Regex("(\\d+)\\s*/\\s*[A-Za-z0-9]+")
private val INDOOR_NOISE = Regex("(?:\\b(?:kat|daire|ic\\s*kapi|iç\\s*kapı)\\s*:?\\s*-?\\d+[A-Za-z]?|\\b[kd]\\s*[:.]\\s*-?\\d+[A-Za-z]?|\\b\\d{1,2}\\.\\s*kat\\b|\\b[A-Za-z]\\s+blok\\b|\\bblok\\s*:?\\s*(?:\\d+[A-Za-z]?|[A-Za-z])\\b)", RegexOption.IGNORE_CASE)
private val POSTAL_CODE = Regex("\\b\\d{5}\\b")
private val ORDINAL_OR_STREET_NUM = Regex("(?:\\b\\d{1,4}\\.\\s*(?:levent|kordon|köprü|kopru|yıl|yil|sanayi|kısım|kisim|etap|sokak|sokagi|sokağı|sok\\.?|sk\\.?|cadde|caddesi|cad\\.?|cd\\.?|bulvar|bulvari|bulvarı|blv\\.?)(?![A-Za-zÇĞİÖŞÜçğıöşü])|\\b\\d{3,4}\\s+(?:sokak|sokagi|sokağı|sok\\.?|sk\\.?|cadde|caddesi|cad\\.?|cd\\.?)(?![A-Za-zÇĞİÖŞÜçğıöşü])|\\b15\\s*temmuz\\b|\\b19\\s*may[ıi]s\\b|\\b29\\s*ekim\\b|\\b23\\s*nisan\\b|\\b30\\s*a[ğg]ustos\\b|\\b18\\s*mart\\b|\\b9\\s*eyl[üu]l\\b)", RegexOption.IGNORE_CASE)
private val EXPLICIT_HOUSE_NUM = Regex("\\b(?:no\\.?|numara|kap[ıi]\\s*no\\.?)\\s*:?\\s*(\\d{1,4}(?:\\s*[/\\-]\\s*[A-Za-z0-9]+|[A-Za-z])?)\\b", RegexOption.IGNORE_CASE)
private val STANDALONE_HOUSE_NUM = Regex("\\b(\\d{1,4}(?:\\s*[/\\-]\\s*[A-Za-z0-9]+|[A-Za-z])?)\\b")
private val STREET_SUFFIX = Regex("\\b(?:caddesi|sokağı|sokagi|bulvarı|bulvari|yolu|meydanı|meydani|cad\\.?|sok\\.?)\\b", RegexOption.IGNORE_CASE)
private val TRANSIT_LINE_CODE = Regex("^[A-Za-zÇĞİÖŞÜçğıöşü]{0,2}\\d{1,3}[A-Za-z]{0,2}$")
private val NEARBY_CATEGORY_KEYS = setOf(
    "eczane", "market", "atm", "firin", "pastane", "kafe", "lokanta", "hastane", "tuvalet",
    "restoran", "banka", "bakkal", "cami", "park", "otopark", "kuafor", "berber", "benzinlik", "kargo",
)

internal fun withinSearchArea(lat: Double, lon: Double, near: LatLon, bounds: List<Double>?): Boolean {
    if (bounds != null && bounds.size == 4) {
        val inBounds = lat in (bounds[0] - 0.25)..(bounds[2] + 0.25) && lon in (bounds[1] - 0.25)..(bounds[3] + 0.25)
        return inBounds || meters(near.lat, near.lon, lat, lon) <= 80_000.0
    }
    return lat in 35.5..42.5 && lon in 25.5..45.2
}

internal fun looksLikeAddress(q: String): Boolean = extractHouseNumber(q) != null

internal fun extractHouseNumber(q: String): String? {
    val t = q.trim()
    if (t.length < 4 || !t.any { it.isDigit() } || !t.any { it.isLetter() }) return null
    val match = EXPLICIT_HOUSE_NUM.find(t) ?: run {
        val cleaned = ORDINAL_OR_STREET_NUM.replace(POSTAL_CODE.replace(INDOOR_NOISE.replace(t, " "), " "), " ")
        STANDALONE_HOUSE_NUM.findAll(cleaned).lastOrNull()
    } ?: return null
    return match.groupValues[1]
        .replace(Regex("\\s*/\\s*"), "/")
        .replace(Regex("\\s*-\\s*"), "-")
        .trim()
        .takeIf { it.isNotEmpty() }
}

internal fun expandAddressQueries(q: String, local: List<Place>): List<String> {
    val num = extractHouseNumber(q) ?: return emptyList()
    val fromLocal = local
        .filter { it.kind == "street" || STREET_SUFFIX.containsMatchIn(it.name) }
        .distinctBy { fold(it.name) to fold(it.area) }
        .take(1)
        .map { st -> listOfNotNull("${st.name} No:$num", st.area.takeIf { it.isNotBlank() }).joinToString(", ") }
    if (fromLocal.isNotEmpty()) return fromLocal
    val stripped = POSTAL_CODE.replace(INDOOR_NOISE.replace(q, " "), " ")
    val numPattern = num.split('/').joinToString("\\s*/\\s*") { part ->
        part.split('-').joinToString("\\s*-\\s*") { Regex.escape(it) }
    }
    val withoutNum = EXPLICIT_HOUSE_NUM.replace(stripped, " ").let { s ->
        if (s != stripped) s else Regex("\\b$numPattern\\b").findAll(s).lastOrNull()?.let { m -> s.removeRange(m.range) } ?: s
    }
    val reorderedBase = normalizeTurkishAddress(withoutNum)
    if (reorderedBase.count { it.isLetter() } < 3) return emptyList()
    val candidate = "$reorderedBase No:$num"
    return if (fold(candidate) != fold(normalizeTurkishAddress(q))) listOf(candidate) else emptyList()
}

internal fun shouldSearchOnline(q: String): Boolean {
    val t = q.trim()
    if (t.length < 3) return false
    if (fold(t) in NEARBY_CATEGORY_KEYS) return false
    if (TRANSIT_LINE_CODE.matches(t)) return false
    return true
}

internal fun normalizeTurkishAddress(q: String): String {
    var s = INDOOR_NOISE.replace(q.trim(), " ")
    s = ADDR_MAH_PREFIX.replace(s, "Mahallesi")
    s = ADDR_CAD_PREFIX.replace(s, "Caddesi")
    s = ADDR_SOK_PREFIX.replace(s, "Sokağı")
    s = ADDR_BLV_PREFIX.replace(s, "Bulvarı")
    return s.replace(Regex("\\s+"), " ").trim()
}

private fun stripSlashAndNo(q: String): String =
    ADDR_NO_PREFIX.replace(SLASH_HOUSE_NUM.replace(q, "$1"), "").replace(Regex("\\s+"), " ").trim()

internal fun mergePlaces(primary: List<Place>, secondary: List<Place>, limit: Int = 15): List<Place> {
    val merged = ArrayList<Place>(limit)
    for (p in primary + secondary) {
        if (merged.none { fold(it.name) == fold(p.name) && meters(it.lat, it.lon, p.lat, p.lon) < 120.0 }) {
            merged.add(p)
            if (merged.size == limit) break
        }
    }
    return merged
}

internal fun mergeSearchResults(q: String, remote: List<Place>, local: List<Place>, near: LatLon, limit: Int = 15): List<Place> {
    if (remote.isEmpty()) return local.take(limit)
    if (local.isEmpty()) return remote.take(limit)
    val deduped = ArrayList<Place>(remote.size + local.size)
    val localOrder = HashMap<Place, Int>()
    for ((idx, p) in local.withIndex()) {
        deduped.add(p)
        localOrder[p] = idx
    }
    for (p in remote) {
        val dupIdx = deduped.indexOfFirst { fold(it.name) == fold(p.name) && meters(it.lat, it.lon, p.lat, p.lon) < 120.0 }
        if (dupIdx < 0) deduped.add(p)
        else if (p.area.length > deduped[dupIdx].area.length) {
            val prevIdx = localOrder[deduped[dupIdx]]
            deduped[dupIdx] = p
            if (prevIdx != null) localOrder[p] = prevIdx
        }
    }
    if (looksLikeAddress(q)) {
        val numBase = extractHouseNumber(q)?.substringBefore("/")?.substringBefore("-")
        val exactNumRegex = numBase?.let { Regex("\\bno:\\s*${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE) }
        return deduped.sortedWith(
            compareBy<Place>(
                { p ->
                    val hasNo = "no:" in fold(p.name)
                    when {
                        hasNo && (exactNumRegex == null || exactNumRegex.containsMatchIn(p.name)) -> 0
                        hasNo -> 1
                        p.kind == "street" || STREET_SUFFIX.containsMatchIn(p.name) -> 2
                        else -> 3
                    }
                },
                { p -> meters(near.lat, near.lon, p.lat, p.lon) / 1000.0 },
            ),
        ).take(limit)
    }
    val qFold = fold(q.trim())
    val qWords = qFold.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
    fun wordTier(p: Place): Int {
        val nameFold = fold(p.name)
        val combined = "$nameFold ${fold(p.area)}"
        return when {
            qWords.isNotEmpty() && qWords.all { it in nameFold } -> 0
            qWords.isNotEmpty() && qWords.all { it in combined } -> 1
            else -> 2
        }
    }
    // Preserve Places.kt's smart ranking when local already has strong full-word matches.
    val localHasStrong = local.isNotEmpty() && wordTier(local.first()) == 0
    if (localHasStrong) {
        val remoteFull = deduped.filter { it !in localOrder && wordTier(it) == 0 }
        val localItems = deduped.filter { it in localOrder }.sortedBy { localOrder[it] ?: Int.MAX_VALUE }
        val remoteRest = deduped.filter { it !in localOrder && wordTier(it) > 0 }
        return (localItems + remoteFull + remoteRest).take(limit)
    }
    return deduped.sortedWith(
        compareBy<Place>(
            { wordTier(it) },
            { p ->
                val nameFold = fold(p.name)
                when {
                    nameFold == qFold -> 0
                    nameFold.startsWith(qFold) -> 1
                    else -> 2
                }
            },
            { p -> localOrder[p] ?: Int.MAX_VALUE },
            { p -> meters(near.lat, near.lon, p.lat, p.lon) / 1000.0 },
        ),
    ).take(limit)
}

internal fun parsePhoton(json: String, near: LatLon, bounds: List<Double>? = null): List<Place> {
    val root = runCatching { AppJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return emptyList()
    val features = root["features"] as? JsonArray ?: return emptyList()
    val out = ArrayList<Place>(6)
    for (el in features) {
        val obj = el as? JsonObject ?: continue
        val props = obj["properties"] as? JsonObject ?: continue
        val coords = (obj["geometry"] as? JsonObject)?.get("coordinates")?.let { it as? JsonArray } ?: continue
        if (coords.size < 2) continue
        val lon = (coords[0] as? JsonPrimitive)?.doubleOrNull ?: continue
        val lat = (coords[1] as? JsonPrimitive)?.doubleOrNull ?: continue
        val cc = (props["countrycode"] as? JsonPrimitive)?.contentOrNull
        if (cc != null && !cc.equals("TR", ignoreCase = true)) continue
        if (!withinSearchArea(lat, lon, near, bounds)) continue
        fun str(key: String) = (props[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val name = str("name")
        val street = str("street")
        val housenumber = str("housenumber")
        val streetLine = listOfNotNull(street, housenumber?.let { "No:$it" }).joinToString(" ")
        val title = when {
            !name.isNullOrBlank() && !housenumber.isNullOrBlank() && !street.isNullOrBlank() -> "$name ($streetLine)"
            !name.isNullOrBlank() -> name
            streetLine.isNotBlank() -> streetLine
            else -> continue
        }
        val area = listOfNotNull(
            if (!name.isNullOrBlank() && streetLine.isNotBlank() && streetLine !in title) streetLine else null,
            str("locality"),
            str("district"),
            str("county"),
            str("city"),
        ).filterNot { it.equals(title, ignoreCase = true) }.distinct().joinToString(", ")
        val candidate = Place(title, lat, lon, kind = "place", area = area)
        if (out.none { fold(it.name) == fold(candidate.name) && meters(it.lat, it.lon, candidate.lat, candidate.lon) < 60.0 }) {
            out.add(candidate)
            if (out.size == 6) break
        }
    }
    return out
}

private suspend fun geocodeAddress(context: Context, q: String, near: LatLon, bounds: List<Double>?, cityName: String?): List<Place> = coroutineScope {
    val sys = async { systemGeocode(context, q, near, bounds, cityName) }
    val phot = async { photonSearch(q, near, bounds) }
    mergePlaces(sys.await(), phot.await(), limit = 10)
}

internal fun formatGeocodedAddress(
    thoroughfare: String?,
    subThoroughfare: String?,
    featureName: String?,
    subLocality: String?,
    subAdminArea: String?,
    adminArea: String?,
    addressLine: String?,
    lat: Double,
    lon: Double,
): Place? {
    val street = thoroughfare?.trim()?.takeIf { it.isNotEmpty() }
    val num = subThoroughfare?.trim()?.let { ADDR_NO_PREFIX.replace(it, "").trim() }?.takeIf { it.isNotEmpty() }
    val feature = featureName?.trim()?.takeIf { it.isNotEmpty() }
    val streetLine = listOfNotNull(street, num?.let { "No:$it" }).joinToString(" ")
    val title = when {
        streetLine.isNotBlank() -> {
            val featureNorm = feature?.let { ADDR_NO_PREFIX.replace(it, "").trim() }
            if (feature != null && feature.length > 1 && !featureNorm.equals(num, true) && !feature.equals(street, true) && !feature.equals(adminArea, true) && !feature.all { it.isDigit() }) {
                "$feature ($streetLine)"
            } else streetLine
        }
        feature != null && !feature.equals(adminArea, true) -> feature
        else -> addressLine?.substringBefore(",")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    }
    val area = listOfNotNull(
        subLocality?.trim()?.takeIf { it.isNotEmpty() },
        subAdminArea?.trim()?.takeIf { it.isNotEmpty() },
        adminArea?.trim()?.takeIf { it.isNotEmpty() },
    ).filterNot { it.equals(title, ignoreCase = true) }.distinct().joinToString(", ")
        .ifBlank { addressLine?.trim().orEmpty() }
    return Place(title, lat, lon, kind = "place", area = area)
}

private suspend fun fetchGeocode(geocoder: Geocoder, query: String, bbox: List<Double>?): List<Address> = try {
    withTimeoutOrNull(3_000L) {
        if (Build.VERSION.SDK_INT >= 33) {
            suspendCancellableCoroutine { cont ->
                val listener = object : Geocoder.GeocodeListener {
                    override fun onGeocode(result: MutableList<Address>) {
                        if (cont.isActive) cont.resume(result)
                    }
                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                }
                if (bbox != null) geocoder.getFromLocationName(query, 6, bbox[0], bbox[1], bbox[2], bbox[3], listener)
                else geocoder.getFromLocationName(query, 6, listener)
            }
        } else {
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                if (bbox != null) geocoder.getFromLocationName(query, 6, bbox[0], bbox[1], bbox[2], bbox[3]).orEmpty()
                else geocoder.getFromLocationName(query, 6).orEmpty()
            }
        }
    }.orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    emptyList()
}

private suspend fun systemGeocode(context: Context, q: String, near: LatLon, bounds: List<Double>?, cityName: String?): List<Place> {
    if (!runCatching { Geocoder.isPresent() }.getOrDefault(false)) return emptyList()
    val cleaned = normalizeTurkishAddress(q)
    val fullQuery = if (!cityName.isNullOrBlank() && fold(cityName) !in fold(cleaned)) "$cleaned, $cityName" else cleaned
    val bbox = listOf(
        bounds?.takeIf { it.size == 4 }?.let { it[0] - 0.05 } ?: (near.lat - 0.5),
        bounds?.takeIf { it.size == 4 }?.let { it[1] - 0.05 } ?: (near.lon - 0.5),
        bounds?.takeIf { it.size == 4 }?.let { it[2] + 0.05 } ?: (near.lat + 0.5),
        bounds?.takeIf { it.size == 4 }?.let { it[3] + 0.05 } ?: (near.lon + 0.5),
    )
    val geocoder = Geocoder(context, TR)
    var addresses = fetchGeocode(geocoder, fullQuery, bbox).ifEmpty { fetchGeocode(geocoder, fullQuery, null) }
    if (addresses.isEmpty()) {
        val stripped = stripSlashAndNo(cleaned)
        if (stripped != cleaned && stripped.length >= 3) {
            val fallbackQuery = if (!cityName.isNullOrBlank() && fold(cityName) !in fold(stripped)) "$stripped, $cityName" else stripped
            addresses = fetchGeocode(geocoder, fallbackQuery, bbox).ifEmpty { fetchGeocode(geocoder, fallbackQuery, null) }
        }
    }
    val out = ArrayList<Place>(6)
    for (a in addresses) {
        if (!a.hasLatitude() || !a.hasLongitude()) continue
        if (a.countryCode != null && !a.countryCode.equals("TR", ignoreCase = true)) continue
        if (!withinSearchArea(a.latitude, a.longitude, near, bounds)) continue
        val p = formatGeocodedAddress(
            a.thoroughfare,
            a.subThoroughfare,
            a.featureName,
            a.subLocality,
            a.subAdminArea,
            a.adminArea,
            if (a.maxAddressLineIndex >= 0) a.getAddressLine(0) else null,
            a.latitude,
            a.longitude,
        ) ?: continue
        if (out.none { fold(it.name) == fold(p.name) && meters(it.lat, it.lon, p.lat, p.lon) < 60.0 }) {
            out.add(p)
            if (out.size == 6) break
        }
    }
    return out
}

private suspend fun systemReverseGeocode(context: Context, lat: Double, lon: Double): String? {
    if (!runCatching { Geocoder.isPresent() }.getOrDefault(false)) return null
    val geocoder = Geocoder(context, TR)
    val addresses: List<Address> = try {
        withTimeoutOrNull(1_500L) {
            if (Build.VERSION.SDK_INT >= 33) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(result: MutableList<Address>) {
                            if (cont.isActive) cont.resume(result)
                        }
                        override fun onError(errorMessage: String?) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    })
                }
            } else {
                withContext(Dispatchers.IO) {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lon, 1).orEmpty()
                }
            }
        }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
    val a = addresses.firstOrNull() ?: return null
    return formatGeocodedAddress(
        a.thoroughfare,
        a.subThoroughfare,
        a.featureName,
        a.subLocality,
        a.subAdminArea,
        a.adminArea,
        if (a.maxAddressLineIndex >= 0) a.getAddressLine(0) else null,
        lat,
        lon,
    )?.name
}

private fun fetchPhoton(query: String, near: LatLon, bounds: List<Double>?, bboxParam: String): List<Place> {
    val encoded = URLEncoder.encode(query, "UTF-8")
    val url = "https://photon.komoot.io/api?q=$encoded&lat=${near.lat}&lon=${near.lon}&limit=8$bboxParam"
    return try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 4_000
            setRequestProperty("User-Agent", "SafRota/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (c.responseCode !in 200..299) emptyList()
            else parsePhoton(c.inputStream.bufferedReader().use { it.readText() }, near, bounds)
        } finally {
            c.disconnect()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
}

private suspend fun photonSearch(q: String, near: LatLon, bounds: List<Double>? = null): List<Place> = withContext(Dispatchers.IO) {
    val cleaned = normalizeTurkishAddress(ADDR_NO_PREFIX.replace(q.trim(), ""))
    val bboxParam = bounds?.takeIf { it.size == 4 }?.let { "&bbox=${it[1] - 0.05},${it[0] - 0.05},${it[3] + 0.05},${it[2] + 0.05}" }.orEmpty()
    val first = fetchPhoton(cleaned, near, bounds, bboxParam)
    if (first.isNotEmpty()) return@withContext first
    if (coroutineContext.isActive && SLASH_HOUSE_NUM.containsMatchIn(cleaned)) {
        return@withContext fetchPhoton(SLASH_HOUSE_NUM.replace(cleaned, "$1"), near, bounds, bboxParam)
    }
    emptyList()
}
