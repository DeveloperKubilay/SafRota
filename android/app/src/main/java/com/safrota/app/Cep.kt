package com.safrota.app

import java.io.InputStream
import java.time.Instant
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.zip.GZIPInputStream
import kotlin.math.roundToInt

private const val NONE = Int.MAX_VALUE
private const val DAY = 86_400
private const val ROUNDS = 6 // en çok beş aktarma
private const val CHANGE = 60 // aktarmada en az bir dakika
internal const val PACE = 1.2 // yürüme hızı, m/sn
internal const val BEND = 1.3 // sokaklar kuş uçuşundan bu kadar uzundur

/** Sıkıştırılmış veri dosyası: değişken uzunlukta sayılar ve utf8 yazılar. */
class Bytes(file: InputStream, mark: String) {
    private val b = file.use { GZIPInputStream(it).use { g -> g.readBytes() } }
    private var i = 3
    init { require(b.size > 3 && String(b, 0, 3, Charsets.US_ASCII) == mark) { "Veri dosyası tanınmadı" } }
    fun n(): Int { var v = 0; var s = 0; while (true) { val x = b[i++].toInt(); v = v or ((x and 127) shl s); if (x >= 0) return v; s += 7 } }
    fun z(): Int { val v = n(); return if (v and 1 == 0) v / 2 else -(v / 2) - 1 }
    fun s(): String { val l = n(); return String(b, i, l, Charsets.UTF_8).also { i += l } }
    fun bytes(size: Int): ByteArray = b.copyOfRange(i, i + size).also { i += size }
}

/**
 * Bir şehrin bütün seferleri ve duraklar arası yürüyüşleri; rota telefonda bulunur.
 * Zamanlar dosyanın ilk gününün gece yarısından beri geçen saniyedir.
 */
class Cep(file: InputStream) {
    class Pattern(val line: Int, val head: String, val code: String, val stops: IntArray, val at: IntArray, val runs: List<Pair<Int, IntArray>>)

    val firstDay: Int
    val days: Int
    val lines: List<LineBrief>
    val ids: Array<String>
    val names: Array<String>
    val codes: Array<String>
    val lat: DoubleArray
    val lon: DoubleArray
    val patterns: List<Pattern>
    private val services: List<ByteArray>
    /** Durak -> [kalıp, sıradaki yeri]... */
    val calls: Array<IntArray>
    /** Durak -> [komşu durak, yürüyüş saniyesi]... */
    val near: Array<IntArray>
    val index: Map<String, Int>

    init {
        val b = Bytes(file, "SR1")
        fun n() = b.n()
        fun z() = b.z()
        fun s() = b.s()
        firstDay = n(); days = n()
        lines = List(n()) { LineBrief(s(), s(), s(), s(), s(), n() == 1) }
        val count = n()
        lat = DoubleArray(count); lon = DoubleArray(count)
        ids = Array(count) { "" }; names = Array(count) { "" }; codes = Array(count) { "" }
        var la = 0; var lo = 0
        for (k in 0 until count) { ids[k] = s(); names[k] = s(); codes[k] = s(); la += z(); lo += z(); lat[k] = la / 1e5; lon[k] = lo / 1e5 }
        index = HashMap<String, Int>(count * 2).also { m -> ids.forEachIndexed { k, v -> m[v] = k } }
        services = List(n()) { b.bytes((days + 7) / 8) }
        patterns = List(n()) {
            val line = n(); val head = s(); val kod = s(); val size = n()
            var e = 0
            val stops = IntArray(size) { e += z(); e }
            e = 0
            val at = IntArray(size) { k -> if (k > 0) e += n(); e }
            Pattern(line, head, kod, stops, at, List(n()) { val sv = n(); e = 0; sv to IntArray(n()) { e += n(); e } })
        }
        val c = Array(count) { ArrayList<Int>() }
        patterns.forEachIndexed { p, x -> x.stops.forEachIndexed { k, v -> c[v].add(p); c[v].add(k) } }
        calls = Array(count) { c[it].toIntArray() }
        val f = Array(count) { ArrayList<Int>(24) }
        for (a in 0 until count) { var to = a; repeat(n()) { to += n(); val sec = n() * 5; f[a].add(to); f[a].add(sec); f[to].add(a); f[to].add(sec) } }
        near = Array(count) { f[it].toIntArray() }
    }

    private val base = firstDay * 86_400L - 3 * 3600 // Türkiye yıl boyu UTC+3
    fun second(epochMs: Long) = Math.floorDiv(epochMs, 1000L).minus(base).toInt()
    fun iso(second: Int): String = Instant.ofEpochSecond(base + second).toString()
    /** Seferlerin hazırlandığı gün. */
    val made: java.time.LocalDate get() = java.time.LocalDate.ofEpochDay(firstDay + 1L)

    /** Dosyanın son gününden sonrası için son haftanın aynı günü geçerli sayılır: uygulama güncellenmese de saatler bitmez. */
    fun runs(service: Int, day: Int): Boolean {
        val d = if (day < days) day else days - 7 + (day - days) % 7
        return d >= 0 && services[service][d shr 3].toInt() shr (d and 7) and 1 == 1
    }

    private val known = object : LinkedHashMap<Int, AtomicReferenceArray<IntArray?>>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, AtomicReferenceArray<IntArray?>>) = size > 3 }
    @Synchronized private fun table(day: Int) = known.getOrPut(day) { AtomicReferenceArray(patterns.size) }
    /** Kalıbın dün, bugün ve yarınki kalkışları, sıralı. */
    fun starts(p: Int, day: Int): IntArray = table(day).let { t ->
        t.get(p) ?: ArrayList<Int>().also { l ->
            for (d in day - 1..day + 1) for ((sv, at) in patterns[p].runs) if (runs(sv, d)) for (x in at) l.add(d * DAY + x)
        }.toIntArray().also { it.sort(); t.set(p, it) }
    }

    // ---- Yürüyüş ----

    /** Bir noktadan yürünebilen duraklar ve süreleri. */
    class Reach(val seconds: IntArray, val stops: IntArray)

    /**
     * Durak durak yayılır; kuş uçuşu yalnız en yakın durağa kadar kullanılır. Böylece Haliç'in ya da otoyolun karşısı yakın sanılmaz.
     */
    fun reach(at: LatLon, limit: Int): Reach {
        val sec = IntArray(ids.size) { NONE }
        val queue = PriorityQueue<Long>()
        fun put(s: Int, v: Int) { if (v <= limit && v < sec[s]) { sec[s] = v; queue.add(v.toLong() shl 32 or s.toLong()) } }
        val close = ids.indices.filter { Math.abs(lat[it] - at.lat) < 0.02 && Math.abs(lon[it] - at.lon) < 0.025 }.map { it to meters(at.lat, at.lon, lat[it], lon[it]) }.sortedBy { it.second }
        val first = close.firstOrNull()?.second ?: 0.0
        for ((s, m) in close.take(6)) if (m <= first + 150) put(s, if (m < 15) 0 else (m * BEND / PACE).roundToInt())
        while (true) {
            val x = queue.poll() ?: break
            val s = x.toInt(); val v = (x ushr 32).toInt()
            if (v > sec[s]) continue
            val e = near[s]
            for (k in e.indices step 2) put(e[k], v + e[k + 1])
        }
        return Reach(sec, sec.indices.filter { sec[it] != NONE }.toIntArray())
    }

    /** Sokaktan ölçülmüş süreler. */
    fun measured(seconds: Map<String, Int>): Reach {
        val sec = IntArray(ids.size) { NONE }
        for ((id, s) in seconds) index[id]?.let { sec[it] = s }
        return Reach(sec, sec.indices.filter { sec[it] != NONE }.toIntArray())
    }

    /** Baştan sona yürüyüş (sn); [limit] içinde değilse null. */
    fun onFoot(from: LatLon, to: LatLon, limit: Int): Int? {
        val m = meters(from.lat, from.lon, to.lat, to.lon)
        if (m * BEND / PACE > limit * 1.3) return null
        val a = reach(from, limit)
        val z = reach(to, 600)
        val around = z.stops.minOfOrNull { s -> if (a.seconds[s] == NONE) NONE else a.seconds[s] + z.seconds[s] } ?: NONE
        // Yan yana iki nokta için durağa uğramak gerekmez.
        val straight = if (m < 350) (m * BEND / PACE).roundToInt() else NONE
        return minOf(around, straight).takeIf { it <= limit }
    }

    // ---- Rota ----

    /** Bir araçla yapılan yol: [pattern] kalıbının [start] kalkışlı seferiyle [a]. duraktan [b]. durağa. */
    class Ride(val pattern: Int, val a: Int, val b: Int, val start: Int)
    class Trip(val access: Int, val rides: List<Ride>, val egress: Int, val leave: Int, val arrive: Int)

    /** RAPTOR: her turda bir araç daha. İleriye en erken varışı, geriye en geç çıkışı bulur; geriye giderken zaman eksi işaretlidir. */
    private inner class Scan(val forward: Boolean, val day: Int) {
        val n = ids.size
        val cost = Array(ROUNDS + 1) { IntArray(n) }
        val ride = Array(ROUNDS + 1) { IntArray(n) }
        val label = Array(ROUNDS + 1) { IntArray(n) }
        val walked = Array(ROUNDS + 1) { IntArray(n) }
        val best = IntArray(n)
        val goal = IntArray(ROUNDS + 1)
        val goalStop = IntArray(ROUNDS + 1)
        var labels = IntArray(1 shl 14)
        var used = 0
        val first = IntArray(patterns.size)

        fun run(
            from: Reach,
            to: Reach,
            time: Int,
            rounds: Int,
            excludeLines: Set<Int> = emptySet(),
            railRound: Int = 0,
        ) {
            best.fill(NONE); used = 0; goal.fill(NONE); cost[0].fill(NONE)
            var end = NONE
            var marked = IntArray(n); var many = 0
            for (s in from.stops) { val c = (if (forward) time else -time) + from.seconds[s]; cost[0][s] = c; best[s] = c; marked[many++] = s }
            val seen = BooleanArray(n)
            for (k in 1..rounds) {
                cost[k].fill(NONE); ride[k].fill(NONE); walked[k].fill(-1)
                first.fill(-1)
                val queue = ArrayList<Int>()
                for (m in 0 until many) {
                    val c = calls[marked[m]]
                    for (x in c.indices step 2) {
                        val p = c[x]; val i = c[x + 1]
                        val lineIdx = patterns[p].line
                        if (lineIdx in excludeLines) continue
                        if (railRound > 0 && k == railRound && lines[lineIdx].mode == "bus") continue
                        if (first[p] < 0) { queue.add(p); first[p] = i } else if (if (forward) i < first[p] else i > first[p]) first[p] = i
                    }
                }
                many = 0; marked = IntArray(n); seen.fill(false)
                for (p in queue) {
                    val times = starts(p, day)
                    if (times.isEmpty()) continue
                    val x = patterns[p]
                    var trip = NONE; var on = -1
                    var i = first[p]
                    while (i in x.stops.indices) {
                        val s = x.stops[i]; val at = x.at[i]
                        if (trip != NONE) {
                            val c = if (forward) trip + at else -(trip + at)
                            if (c < best[s] && c < end) {
                                best[s] = c; cost[k][s] = c; ride[k][s] = c
                                if (used + 4 > labels.size) labels = labels.copyOf(labels.size * 2)
                                label[k][s] = used
                                labels[used++] = p; labels[used++] = on; labels[used++] = i; labels[used++] = trip
                                if (!seen[s]) { seen[s] = true; marked[many++] = s }
                            }
                        }
                        val before = cost[k - 1][s]
                        if (before != NONE) {
                            val ready = if (k > 1) before + CHANGE else before
                            val f = if (forward) after(times, ready - at) else upTo(times, -ready - at)
                            if (f != NONE && (trip == NONE || (if (forward) f < trip else f > trip))) { trip = f; on = i }
                        }
                        i += if (forward) 1 else -1
                    }
                }
                val rode = many
                for (m in 0 until rode) {
                    val s = marked[m]; val e = near[s]
                    for (x in e.indices step 2) {
                        val z = e[x]; val c = ride[k][s] + e[x + 1]
                        if (c < best[z] && c < end) { best[z] = c; cost[k][z] = c; walked[k][z] = s; if (!seen[z]) { seen[z] = true; marked[many++] = z } }
                    }
                }
                for (m in 0 until rode) {
                    val s = marked[m]
                    if (to.seconds[s] == NONE) continue
                    val c = ride[k][s] + to.seconds[s]
                    if (c < end) { end = c; goal[k] = c; goalStop[k] = s }
                }
                if (many == 0) break
            }
        }

        fun trip(k: Int, from: Reach, to: Reach): Trip {
            val rides = ArrayList<Ride>()
            var s = goalStop[k]
            val last = s
            for (r in k downTo 1) {
                val l = label[r][s]
                val p = labels[l]; val on = labels[l + 1]; val off = labels[l + 2]
                rides.add(Ride(p, minOf(on, off), maxOf(on, off), labels[l + 3]))
                s = patterns[p].stops[on]
                if (r > 1 && walked[r - 1][s] >= 0) s = walked[r - 1][s]
            }
            if (forward) rides.reverse()
            val access = if (forward) from.seconds[s] else to.seconds[last]
            val egress = if (forward) to.seconds[last] else from.seconds[s]
            val a = rides.first(); val z = rides.last()
            return Trip(access, rides, egress, a.start + patterns[a.pattern].at[a.a] - access, z.start + patterns[z.pattern].at[z.b] + egress)
        }
    }

    private fun after(l: IntArray, v: Int): Int { val i = l.binarySearch(v); return if (i >= 0) l[i] else (-i - 1).let { if (it < l.size) l[it] else NONE } }
    private fun upTo(l: IntArray, v: Int): Int { val i = l.binarySearch(v); return if (i >= 0) l[i] else (-i - 2).let { if (it >= 0) l[it] else NONE } }

    /**
     * [time] sonrası (ya da [arriveBy] ise öncesi) bir buçuk saatlik seçenekler. Önce en erken varış bulunur, sonra o varışa
     * yetişen en geç çıkış; böylece durakta boşuna beklenmez.
     */
    fun trips(from: LatLon, to: LatLon, time: Long, arriveBy: Boolean, walk: Int, near: Reach? = null, far: Reach? = null): List<Trip> {
        val a = near ?: reach(from, walk); val z = far ?: reach(to, walk)
        if (a.stops.isEmpty() || z.stops.isEmpty()) return emptyList()
        val t0 = second(time); val day = Math.floorDiv(t0, DAY)
        val ahead = Scan(true, day); val back = Scan(false, day)
        val out = LinkedHashMap<List<Int>, Trip>()
        fun isTrunk(lineIdx: Int) = lines[lineIdx].let { it.mode != "bus" || metrobus(it.id) }

        fun collect(excludeLines: Set<Int>, railAtSecond: Boolean, maxTurns: Int) {
            val asked = HashSet<Pair<Int, Int>>()
            var t = t0
            for (turn in 0 until maxTurns) {
                if (if (arriveBy) t < t0 - 5400 else t > t0 + 5400) break
                val one = if (arriveBy) back else ahead; val two = if (arriveBy) ahead else back
                val o = if (arriveBy) z else a; val d = if (arriveBy) a else z
                one.run(o, d, t, ROUNDS, excludeLines, if (railAtSecond && !arriveBy) 2 else 0)
                val goals = (1..ROUNDS).filter { one.goal[it] != NONE }.map { it to if (arriveBy) -one.goal[it] else one.goal[it] }
                if (goals.isEmpty()) break
                val fresh = ArrayList<Trip>()
                for ((k, at) in goals) if (asked.add(k to at)) {
                    two.run(d, o, at, k, excludeLines, if (railAtSecond && k >= 2) (if (arriveBy) 2 else k - 1) else 0)
                    // Az aktarmalı olan, istenen saatten önce çıkmayı gerektirebilir; o seçenek değildir.
                    for (r in 1..k) if (two.goal[r] != NONE) two.trip(r, d, o).takeIf { if (arriveBy) it.arrive <= t0 else it.leave >= t0 }?.let { fresh.add(it) }
                }
                for (x in fresh) out.putIfAbsent(x.rides.flatMap { listOf(it.pattern, it.a, it.b, it.start) }, x)
                t = if (arriveBy) minOf(t - 60, (fresh.maxOfOrNull { it.arrive } ?: t) - 60) else maxOf(t + 60, (fresh.minOfOrNull { it.leave } ?: t) + 60)
            }
        }

        collect(emptySet(), false, 12)
        if (out.isNotEmpty()) {
            val best = if (arriveBy) out.values.maxByOrNull { it.leave } else out.values.minByOrNull { it.arrive }
            val directBuses = out.values
                .filter { it.rides.size == 1 && !isTrunk(patterns[it.rides[0].pattern].line) }
                .map { patterns[it.rides[0].pattern].line }
                .toSet()
            val firstBus = best?.rides?.firstOrNull()?.let { patterns[it.pattern].line }?.takeIf { !isTrunk(it) }
            if (firstBus != null) collect(directBuses + firstBus, false, 3)
            collect(directBuses, true, 2)
            if (firstBus != null) collect(directBuses + firstBus, true, 2)
        }
        return out.values.toList()
    }

    fun walkBetween(a: Int, b: Int): Int { val e = near[a]; for (k in e.indices step 2) if (e[k] == b) return e[k + 1]; return 0 }

    // ---- Durak panosu ----

    class Departure(val pattern: Int, val pos: Int, val at: Int)
    /** Duraktan [from] saniyesinden sonraki kalkışlar; son durak sayılmaz. */
    fun departures(stop: Int, from: Int, most: Int, only: (Pattern, Int) -> Boolean = { _, _ -> true }): List<Departure> {
        val out = ArrayList<Departure>()
        val c = calls[stop]
        for (k in c.indices step 2) {
            val p = c[k]; val i = c[k + 1]; val x = patterns[p]
            if (i == x.stops.lastIndex || !only(x, i)) continue
            val l = starts(p, Math.floorDiv(from, DAY))
            var j = l.binarySearch(from - x.at[i]).let { if (it >= 0) it else -it - 1 }
            var n = 0
            while (j < l.size && n++ < most) out.add(Departure(p, i, l[j++] + x.at[i]))
        }
        return out.sortedBy { it.at }.distinctBy { Triple(patterns[it.pattern].line, patterns[it.pattern].head, it.at) }.take(most)
    }

    /** Aynı yer: aynı durak ya da aynı adlı yakındaki eşi. */
    fun same(a: Int, b: Int) = a == b || names[a] == names[b] && meters(lat[a], lon[a], lat[b], lon[b]) < 200
}
