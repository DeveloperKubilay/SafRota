package com.safrota.app

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal val TR: Locale = Locale.forLanguageTag("tr")
internal val ZONE: ZoneId = ZoneId.of("Europe/Istanbul")
internal val AppJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; coerceInputValues = true }
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm").withZone(ZONE)

@Serializable data class City(
    val id: String, val name: String, val center: List<Double>, val bounds: List<Double> = emptyList(), val live: Boolean = false,
    val stops: Int = 0, val lines: Int = 0, val modes: List<String> = emptyList(), val source: String = "", val scheduleEnded: String? = null, val places: List<Place> = emptyList(),
)
@Serializable data class Cities(val cities: List<City>)

@Serializable data class LineBrief(
    val id: String, val short: String, val long: String = "", val mode: String = "bus", val color: String = "",
    val approx: Boolean = false, val noSchedule: Boolean = false, val today: Int = 0,
)
@Serializable data class Lines(val lines: List<LineBrief>)

@Serializable data class StopRef(val id: String, val name: String, val lat: Double, val lon: Double)
@Serializable data class Encoded(val points: String = "", val precision: Int = 6)
@Serializable data class Direction(val head: String = "", val shape: Encoded? = null, val stops: List<StopRef> = emptyList())
@Serializable data class LineDetail(
    val id: String, val short: String, val long: String = "", val mode: String = "bus", val color: String = "",
    val approx: Boolean = false, val noSchedule: Boolean = false, val live: Boolean = false, val dirs: List<Direction> = emptyList(),
)
@Serializable data class Times(val times: List<String> = emptyList(), val approx: Boolean = false, val from: String = "")

@Serializable data class StopInfo(
    val id: String, val name: String, val lat: Double, val lon: Double, val code: String? = "", val mode: String = "bus", val lines: List<LineBrief> = emptyList(),
)
@Serializable data class BoardRow(
    val lineId: String? = null, val line: String, val mode: String = "bus", val color: String = "", val head: String = "",
    val at: String? = null, val minutes: Int? = null, val stopsAway: Int? = null, val source: String = "schedule",
)
@Serializable data class Board(val stop: StopInfo, val rows: List<BoardRow>, val live: String = "none", val schedule: Boolean = true, val ask: List<String> = emptyList())

@Serializable data class Vehicle(val id: String, val lat: Double, val lon: Double, val dir: String? = null, val head: String = "", val ageMs: Long = 0, val way: String = "", val near: String = "")
@Serializable data class Vehicles(val supported: Boolean = false, val vehicles: List<Vehicle> = emptyList(), val ageMs: Long = 0, val stale: Boolean = false)

@Serializable data class Notice(val line: String = "", val text: String, val `when`: String = "")

@Serializable data class NetworkLine(val id: String, val short: String, val mode: String, val color: String = "", val shape: Encoded? = null, val stops: List<List<Double>> = emptyList())
@Serializable data class Network(val lines: List<NetworkLine>)

@Serializable data class Place(val name: String, val lat: Double, val lon: Double, val kind: String = "place", val area: String = "", val mode: String = "")

@Serializable data class LegStop(val id: String? = null, val name: String, val lat: Double, val lon: Double, val time: String? = null)
@Serializable data class Leg(
    val kind: String, val mode: String = "walk", val line: String = "", val lineId: String? = null, val lineName: String = "", val color: String = "",
    val head: String = "", val approx: Boolean = false, val meters: Int = 0, val seconds: Int = 0,
    val from: LegStop, val to: LegStop, val shape: Encoded = Encoded(), val stops: List<LegStop> = emptyList(),
    /** Aynı duraktan aynı yere giden, yerine binilebilecek hatlar. */
    val alts: List<LineBrief> = emptyList(),
) {
    val isRide get() = kind == "ride"
}
/** Rotadaki bir aracın ve yerine binilebileceklerin durağa geliş saatleri. */
@Serializable data class Arrivals(val rows: List<BoardRow> = emptyList(), val live: String = "none", val ask: List<String> = emptyList())

private val BRT = Regex("istanbul-iett:bus:34(A|AS|B|BZ|C|G|Z|U|T)?")
/** Metrobüs verimizde otobüs hattıdır; yolcu onu ayrı bilir, durakları da ayrıdır. */
fun metrobus(lineId: String?) = lineId != null && BRT.matches(lineId)
fun Leg.modeText() = if (metrobus(lineId)) "Metrobüs" else modeName(mode)

/** "19F, 16 ya da 14B": beklerken binilebilecek hatlar. */
fun Leg.anyLine(): String {
    if (metrobus(lineId)) return "Metrobüs"
    val all = (listOf(line) + alts.map { it.short }).distinct().take(3)
    return if (all.size == 1) line else all.dropLast(1).joinToString(", ") + " ya da " + all.last()
}

/** [l] hattıyla bu adımın aynısı: aynı duraktan biner, aynı yerde iner. O yöne gitmiyorsa null. */
fun Leg.by(l: LineDetail): Leg? {
    for (d in l.dirs) {
        val a = d.stops.indexOfFirst { it.id == from.id }
        if (a < 0) continue
        val z = (a + 1..d.stops.lastIndex).firstOrNull { i -> d.stops[i].let { it.id == to.id || it.name == to.name && meters(it.lat, it.lon, to.lat, to.lon) < 200 } } ?: continue
        val end = d.stops[z]
        val track = Track(decode(d.shape))
        val x = track.project(from.lat, from.lon, early = 25.0)
        val y = x?.let { track.project(end.lat, end.lon, it.first + 50, early = 25.0) }
        val path = if (x == null || y == null || x.second > 150 || y.second > 150) emptyList() else listOf(LatLon(from.lat, from.lon)) + track.between(x.first, y.first) + LatLon(end.lat, end.lon)
        return copy(line = l.short, lineId = l.id, lineName = l.long, color = l.color, head = d.head, alts = emptyList(), shape = if (path.isEmpty()) Encoded() else encode(path),
            to = to.copy(lat = end.lat, lon = end.lon), stops = d.stops.subList(a + 1, z).map { LegStop(it.id, it.name, it.lat, it.lon) })
    }
    return null
}
@Serializable data class Route(
    val start: String, val end: String, val seconds: Int, val transfers: Int = 0, val walkMeters: Int = 0, val walkSeconds: Int = 0,
    val approx: Boolean = false, val legs: List<Leg>, val next: List<String> = emptyList(), val why: List<String> = emptyList(),
    /** Kullanıcı bu araca zaten binmiş. */
    val aboard: Boolean = false,
)
/** Aynı yolculuk; yürüyüş çizgisi sonradan gelmiş olabilir. */
fun Route.like(o: Route) = start == o.start && end == o.end && legs.map { it.lineId } == o.legs.map { it.lineId }

@Serializable data class Plan(val routes: List<Route> = emptyList(), val walk: Route? = null, val walkFirst: Boolean = false)

fun day(iso: String): String = runCatching { java.time.LocalDate.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM", TR)) }.getOrDefault(iso)


/** Haritaya ve aramaya giren durak. */
data class StopPlace(val id: String, val name: String, val lat: Double, val lon: Double, val mode: String, val code: String, val key: String)

data class LatLon(val lat: Double, val lon: Double)

fun clock(iso: String?): String = iso?.let { runCatching { CLOCK.format(Instant.parse(it)) }.getOrNull() } ?: ""
fun epoch(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
fun duration(seconds: Int): String {
    val m = max(1, (seconds / 60.0).roundToInt())
    return if (m < 60) "$m dk" else "${m / 60} sa" + if (m % 60 > 0) " ${m % 60} dk" else ""
}
fun distance(m: Double): String = if (m < 1000) "${max(10, (m / 10).roundToInt() * 10)} m" else String.format(TR, "%.1f km", m / 1000)

/** Aramada "kadikoy" ile "Kadıköy" eşleşsin. */
fun fold(s: String): String = buildString(s.length) {
    for (c in s.lowercase(TR)) append(when (c) { 'ı' -> 'i'; 'ö' -> 'o'; 'ü' -> 'u'; 'ş' -> 's'; 'ç' -> 'c'; 'ğ' -> 'g'; 'â' -> 'a'; 'î' -> 'i'; 'û' -> 'u'; else -> c })
}

fun meters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double =
    hypot((bLat - aLat) * 111_195.0, (bLon - aLon) * 111_195.0 * cos(Math.toRadians((aLat + bLat) / 2)))

fun encode(p: List<LatLon>): Encoded {
    val b = StringBuilder(); var la = 0L; var lo = 0L
    fun put(d: Long) {
        var v = if (d < 0) (d shl 1).inv() else d shl 1
        while (v >= 32) { b.append(((32L or (v and 31)) + 63).toInt().toChar()); v = v shr 5 }
        b.append((v + 63).toInt().toChar())
    }
    for (x in p) {
        val a = Math.round(x.lat * 1e5); val o = Math.round(x.lon * 1e5)
        put(a - la); put(o - lo); la = a; lo = o
    }
    return Encoded(b.toString(), 5)
}

/**
 * Hat ekranından başlatılan yolculuk: rota aramadan, [from] durağından [to] durağına.
 * Saatler türün ortalama hızından tahmindir; takip konumla yürür, tahmin yalnız tünelde devreye girer.
 */
fun rideOn(l: LineDetail, dir: Direction, from: Int, to: Int, now: Long): Route {
    val stops = dir.stops.subList(from, to + 1)
    val speed = when (l.mode) { "metro" -> 9.5; "train" -> 13.0; "tram" -> 5.5; "ferry" -> 6.5; else -> 5.5 } // m/sn, duruşlar dahil
    val points = decode(dir.shape)
    val track = Track(points)
    // Çizginin iki durak arasında kalan parçası; yoksa duraklar düz birleşir.
    val a = if (points.size < 2) null else track.project(stops.first().lat, stops.first().lon, early = 25.0)
    val b = a?.let { track.project(stops.last().lat, stops.last().lon, it.first + 1) }
    val ends = { s: StopRef -> LatLon(s.lat, s.lon) }
    val path = if (a == null || b == null || a.second > 300 || b.second > 300 || b.first <= a.first) stops.map(ends)
        else listOf(ends(stops.first())) + track.between(a.first, b.first) + ends(stops.last())
    var at = now
    val timed = stops.mapIndexed { i, s ->
        if (i > 0) at += (meters(stops[i - 1].lat, stops[i - 1].lon, s.lat, s.lon) * 1.2 / speed * 1000).toLong()
        LegStop(s.id, s.name, s.lat, s.lon, Instant.ofEpochMilli(at).toString())
    }
    val leg = Leg("ride", l.mode, l.short, l.id, l.long, l.color, dir.head, true, seconds = ((at - now) / 1000).toInt(), from = timed.first(), to = timed.last(), shape = encode(path), stops = timed.drop(1).dropLast(1))
    return Route(timed.first().time!!, timed.last().time!!, leg.seconds, approx = true, legs = listOf(leg))
}

/** Durağa gelen araç. [stopsAway] eksi ise araç durağı geçmiştir. */
data class Approach(val vehicle: Vehicle, val stop: StopRef, val stopsAway: Int, val minutes: Int, val walk: Double?, val nextMinutes: Int? = null)

/** Yönünü bildirmeyen araçların yönü, iki konum arasında güzergâh çizgilerinde ileri gidişinden bulunur. */
fun withDirections(l: LineDetail, now: List<Vehicle>, before: List<Vehicle>): List<Vehicle> {
    if (now.all { it.dir != null }) return now
    val d0 = l.dirs.firstOrNull() ?: return now
    val t0 = Track(decode(d0.shape).ifEmpty { d0.stops.map { LatLon(it.lat, it.lon) } })
    val d1 = l.dirs.getOrNull(1)
    val t1 = d1?.let { Track(decode(it.shape).ifEmpty { it.stops.map { s -> LatLon(s.lat, s.lon) } }) }
    val old = before.associateBy { it.id }
    return now.map { v ->
        val o = old[v.id]
        if (v.dir != null || o == null) return@map v
        val a0 = t0.project(o.lat, o.lon); val b0 = t0.project(v.lat, v.lon)
        if (a0 != null && b0 != null && a0.second <= 150 && b0.second <= 150) {
            if (b0.first - a0.first > 40) return@map v.copy(dir = "G")
            if (a0.first - b0.first > 40) return@map v.copy(dir = "D")
        }
        val a1 = t1?.project(o.lat, o.lon); val b1 = t1?.project(v.lat, v.lon)
        if (a1 != null && b1 != null && a1.second <= 150 && b1.second <= 150 && b1.first - a1.first > 40) {
            return@map v.copy(dir = "D")
        }
        v.copy(dir = o.dir)
    }
}

/** [stopId] ya da bana en yakın durağa bu yönde gelen en yakın araç; [follow] verilirse o araç. */
fun approaching(d: Direction, dir: Int, vehicles: List<Vehicle>, me: LatLon?, stopId: String?, follow: String? = null): Approach? {
    if (d.stops.size < 2) return null
    val mine = d.stops.indexOfFirst { it.id == stopId }.takeIf { it >= 0 }
        ?: me?.let { m -> d.stops.indices.minByOrNull { meters(m.lat, m.lon, d.stops[it].lat, d.stops[it].lon) }?.takeIf { meters(m.lat, m.lon, d.stops[it].lat, d.stops[it].lon) < 2_000 } } ?: return null
    val track = Track(decode(d.shape).ifEmpty { d.stops.map { LatLon(it.lat, it.lon) } })
    var last = 0.0
    val at = d.stops.map { s -> (track.project(s.lat, s.lon, last, early = 25.0)?.first ?: last).also { last = it } }
    val head = if (dir == 0) "G" else "D"
    val all = vehicles.filter { if (follow != null) it.id == follow else it.dir == head }.mapNotNull { v ->
        val p = track.project(v.lat, v.lon) ?: return@mapNotNull null
        // İlk durakta bekleyen araç henüz yola çıkmamış olabilir.
        if (p.second > 200 || (follow == null && (p.first > at[mine] + 30 || (p.first < 150 && mine > 0)))) null else v to p.first
    }.sortedByDescending { it.second }
    val best = all.firstOrNull() ?: return null
    fun minutes(gap: Double) = Math.round(maxOf(0.0, gap) / 5.0 / 60).toInt()
    val s = d.stops[mine]
    val gap = at[mine] - best.second
    val away = if (gap < -60) -1 else at.withIndex().count { (i, a) -> i <= mine && a > best.second + 30 }
    return Approach(best.first, s, away, minutes(gap), me?.let { meters(it.lat, it.lon, s.lat, s.lon) }, all.getOrNull(1)?.let { minutes(at[mine] - it.second) })
}

/** Google polyline. Bozuk veri çökme yerine eldeki noktaları verir. */
fun decode(e: Encoded?): List<LatLon> {
    if (e == null || e.points.isEmpty()) return emptyList()
    var f = 1.0
    repeat(e.precision) { f *= 10 }
    val out = ArrayList<LatLon>()
    var i = 0; var lat = 0L; var lon = 0L
    val s = e.points
    fun next(): Long? {
        var shift = 0; var r = 0L
        while (i < s.length) {
            val b = s[i++].code - 63
            r = r or ((b and 31).toLong() shl shift)
            if (b < 32) return if (r and 1L != 0L) (r shr 1).inv() else r shr 1
            shift += 5
        }
        return null
    }
    while (i < s.length) {
        lat += next() ?: break
        lon += next() ?: break
        out += LatLon(lat / f, lon / f)
    }
    return out
}

/** Çizgi üzerinde ilerleme hesabı. */
class Track(private val points: List<LatLon>) {
    private val at = DoubleArray(points.size)
    init { for (i in 1 until points.size) at[i] = at[i - 1] + meters(points[i - 1].lat, points[i - 1].lon, points[i].lat, points[i].lon) }
    val length get() = if (points.isEmpty()) 0.0 else at.last()

    fun between(a: Double, b: Double) = points.filterIndexed { i, _ -> at[i] > a && at[i] < b }

    /** [from] metresinden sonra noktaya en yakın yer: (çizgi başından metre, çizgiye uzaklık). */
    fun project(lat: Double, lon: Double, from: Double = 0.0, to: Double = Double.MAX_VALUE, early: Double = 0.0): Pair<Double, Double>? {
        val all = ArrayList<Pair<Double, Double>>()
        var best: Pair<Double, Double>? = null
        val kx = 111_195.0 * cos(Math.toRadians(lat)); val ky = 111_195.0
        for (i in 1 until points.size) {
            if (at[i] < from || at[i - 1] > to) continue
            val ax = (points[i - 1].lon - lon) * kx; val ay = (points[i - 1].lat - lat) * ky
            val dx = (points[i].lon - lon) * kx - ax; val dy = (points[i].lat - lat) * ky - ay
            val len = dx * dx + dy * dy
            val t = if (len == 0.0) 0.0 else min(1.0, max(0.0, -(ax * dx + ay * dy) / len))
            val d = hypot(ax + t * dx, ay + t * dy)
            val here = at[i - 1] + t * (at[i] - at[i - 1]) to d
            if (early > 0) all += here
            if (best == null || d < best.second) best = here
        }
        if (best == null || early == 0.0) return best
        // Aynı yerden iki kez geçen hatta, [early] metre farkla yetinip ilk geçişi seç.
        val near = best.second + early
        return all.asSequence().dropWhile { it.second > near }.takeWhile { it.second <= near }.minByOrNull { it.second }
    }
}
