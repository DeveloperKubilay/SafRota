package com.safrota.app

import java.io.InputStream
import java.util.PriorityQueue
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val SNAP = 250.0 // yola bundan uzak nokta yola bağlanmaz (m)
private const val SPARE = 25.0 // en yakın yol kopuk olabilir; bu kadar uzağındaki öbür yollar da denenir (m)
private const val CELL = 100.0 // m

/** Duraklar çevresindeki yürünebilir yollar. Yürüyüş sokaktan ölçülür, ağ gerekmez. */
class Streets(private val open: (String) -> InputStream?) {
    /** Kare başına yollar: [nokta sayısı, (enlem, boylam, kavşak mı)...]... (1e-5 derece). */
    private val tiles = object : LinkedHashMap<String, IntArray>(16, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, IntArray>) = size > 40 }
    fun clear() = synchronized(tiles) { tiles.clear() }

    private fun tile(y: Int, x: Int): IntArray = synchronized(tiles) {
        tiles.getOrPut("${y}_$x") {
            val b = open("yol/${y}_$x.z")?.let { Bytes(it, "SW1") } ?: return@getOrPut IntArray(0)
            var out = IntArray(1 shl 14); var n = 0
            var la = y * 5000; var lo = x * 5000
            repeat(b.n()) {
                val size = b.n()
                if (n + 1 + size * 3 > out.size) out = out.copyOf(maxOf(out.size * 2, n + 1 + size * 3))
                out[n++] = size
                repeat(size) { val v = b.n(); la += (v shr 1).let { if (it and 1 == 0) it / 2 else -(it / 2) - 1 }; lo += b.z(); out[n++] = la; out[n++] = lo; out[n++] = v and 1 }
            }
            out.copyOf(n)
        }
    }

    /** [points] çevresindeki [margin] metrelik alanın yol ağı. */
    private inner class Net(points: List<LatLon>, margin: Double) {
        val lat0 = points.map { it.lat }.average(); val lon0 = points.map { it.lon }.average()
        val kx = 1.11195 * cos(Math.toRadians(lat0)); val ky = 1.11195 // 1e-5 derece kaç metre
        fun px(p: LatLon) = (p.lon - lon0) * 1e5 * kx
        fun py(p: LatLon) = (p.lat - lat0) * 1e5 * ky
        val node = HashMap<Long, Int>()
        /** Yol parçası: iki kavşak arası noktalar. */
        inner class Edge(val a: Int, val b: Int, val x: DoubleArray, val y: DoubleArray) { val at = DoubleArray(x.size).also { for (i in 1 until x.size) it[i] = it[i - 1] + hypot(x[i] - x[i - 1], y[i] - y[i - 1]) }; val length get() = at.last() }
        val edges = ArrayList<Edge>()
        val cells = HashMap<Long, ArrayList<Int>>() // [parça, sıra]...
        private fun cell(x: Double, y: Double) = floor(x / CELL).toLong() shl 32 xor (floor(y / CELL).toLong() and 0xffffffffL)
        val out: Array<IntArray>

        init {
            val x1 = points.minOf { px(it) } - margin; val x2 = points.maxOf { px(it) } + margin; val y1 = points.minOf { py(it) } - margin; val y2 = points.maxOf { py(it) } + margin
            fun ty(v: Double) = floor((lat0 + v / ky / 1e5) * 20).toInt()
            fun tx(v: Double) = floor((lon0 + v / kx / 1e5) * 20).toInt()
            val la = Math.round(lat0 * 1e5); val lo = Math.round(lon0 * 1e5)
            val xs = DoubleArray(5000); val ys = DoubleArray(5000)
            // Yol, başladığı karede yazılıdır; komşu kareden taşanlar da gelsin diye bir kare geniş bakılır.
            for (i in ty(y1 - 300)..ty(y2 + 300)) for (j in tx(x1 - 300)..tx(x2 + 300)) {
                val t = tile(i, j); var k = 0
                while (k < t.size) {
                    val end = k + 1 + t[k] * 3; k++
                    var n = 0; var first = 0L; var inside = false
                    while (k < end) {
                        val key = t[k].toLong() shl 32 or (t[k + 1].toLong() and 0xffffffffL)
                        val x = (t[k + 1] - lo) * kx; val y = (t[k] - la) * ky
                        if (n == xs.size) n-- // akla sığmaz uzunlukta tek parça
                        xs[n] = x; ys[n] = y; if (n == 0) first = key
                        if (x in x1..x2 && y in y1..y2) inside = true
                        n++
                        if (t[k + 2] == 1 && n > 1) {
                            if (inside) edges.add(Edge(node.getOrPut(first) { node.size }, node.getOrPut(key) { node.size }, xs.copyOf(n), ys.copyOf(n)))
                            xs[0] = x; ys[0] = y; n = 1; first = key; inside = x in x1..x2 && y in y1..y2
                        }
                        k += 3
                    }
                }
            }
            val l = Array(node.size) { ArrayList<Int>(4) }
            edges.forEachIndexed { e, v ->
                l[v.a].add(e); if (v.b != v.a) l[v.b].add(e)
                for (i in 1 until v.x.size) {
                    // Uzun düz parça geçtiği her hücreye yazılır.
                    val steps = ceil((v.at[i] - v.at[i - 1]) / (CELL / 2)).toInt().coerceAtLeast(1); var last = Long.MIN_VALUE
                    for (s in 0..steps) cell(v.x[i - 1] + (v.x[i] - v.x[i - 1]) * s / steps, v.y[i - 1] + (v.y[i] - v.y[i - 1]) * s / steps).let { c -> if (c != last) { cells.getOrPut(c) { ArrayList() }.run { add(e); add(i) }; last = c } }
                }
            }
            out = Array(node.size) { l[it].toIntArray() }
        }

        /** Noktanın bağlandığı yer: parçanın [along] metresi, yola uzaklığı [off]. */
        inner class Snap(val edge: Int, val along: Double, val off: Double, val x: Double, val y: Double)

        fun snap(p: LatLon): List<Snap> {
            val x = px(p); val y = py(p); val best = HashMap<Int, Snap>()
            for (ring in 0..ceil(SNAP / CELL).toInt()) {
                for (i in -ring..ring) for (j in -ring..ring) if (maxOf(Math.abs(i), Math.abs(j)) == ring) cells[cell(x + i * CELL, y + j * CELL)]?.let { c ->
                    for (k in c.indices step 2) {
                        val e = edges[c[k]]; val b = c[k + 1]; val ax = e.x[b - 1]; val ay = e.y[b - 1]; val dx = e.x[b] - ax; val dy = e.y[b] - ay
                        val len = dx * dx + dy * dy; val t = if (len == 0.0) 0.0 else (((x - ax) * dx + (y - ay) * dy) / len).coerceIn(0.0, 1.0)
                        val qx = ax + t * dx; val qy = ay + t * dy; val d = hypot(x - qx, y - qy)
                        if (d <= SNAP && d < (best[c[k]]?.off ?: Double.MAX_VALUE)) best[c[k]] = Snap(c[k], e.at[b - 1] + t * (e.at[b] - e.at[b - 1]), d, qx, qy)
                    }
                }
                if ((best.values.minOfOrNull { it.off } ?: Double.MAX_VALUE) + SPARE < ring * CELL) break
            }
            val near = best.values.minOfOrNull { it.off } ?: return emptyList()
            return best.values.filter { it.off <= near + SPARE }
        }

        val cost = DoubleArray(node.size) { Double.MAX_VALUE }
        val via = IntArray(node.size) { -1 } // hangi parçadan gelindi
        lateinit var from: List<Snap>

        fun spread(start: List<Snap>, limit: Double, stopAt: List<Snap> = emptyList()) {
            from = start
            val queue = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
            fun put(n: Int, v: Double, e: Int) { if (v <= limit && v < cost[n]) { cost[n] = v; via[n] = e; queue.add(v to n) } }
            for (s in start) { val e = edges[s.edge]; put(e.a, s.off + s.along, -1); put(e.b, s.off + e.length - s.along, -1) }
            while (true) {
                val (v, n) = queue.poll() ?: break
                if (v > cost[n]) continue
                if (stopAt.isNotEmpty() && v > (reach(stopAt)?.first ?: Double.MAX_VALUE)) break
                for (k in out[n]) { val e = edges[k]; put(if (e.a == n) e.b else e.a, v + e.length, k) }
            }
        }

        /** (toplam metre, bağlanma yeri, hangi uçtan; aynı parçadaysa -1) */
        fun reach(to: List<Snap>): Triple<Double, Snap, Int>? {
            var best: Triple<Double, Snap, Int>? = null
            fun offer(v: Double, s: Snap, n: Int) { if (v < (best?.first ?: 1e300)) best = Triple(v, s, n) }
            for (s in to) {
                val e = edges[s.edge]
                if (cost[e.a] < 1e300) offer(cost[e.a] + s.along + s.off, s, e.a)
                if (cost[e.b] < 1e300) offer(cost[e.b] + e.length - s.along + s.off, s, e.b)
                for (f in from) if (f.edge == s.edge) offer(f.off + Math.abs(f.along - s.along) + s.off, s, -1)
            }
            return best
        }

        fun point(x: Double, y: Double) = LatLon(lat0 + y / ky / 1e5, lon0 + x / kx / 1e5)

        fun line(end: Triple<Double, Snap, Int>): List<LatLon> {
            val back = ArrayList<LatLon>()
            fun part(e: Edge, a: Double, b: Double) { // a'dan b'ye, uçlar dahil değil
                val r = e.x.indices.filter { e.at[it] > minOf(a, b) && e.at[it] < maxOf(a, b) }
                for (i in if (a < b) r else r.reversed()) back.add(point(e.x[i], e.y[i]))
            }
            val s = end.second; back.add(point(s.x, s.y))
            if (end.third < 0) { from.filter { it.edge == s.edge }.minBy { it.off + Math.abs(it.along - s.along) }.let { part(edges[s.edge], s.along, it.along); back.add(point(it.x, it.y)) }; return back.reversed() }
            var n = end.third
            edges[s.edge].let { part(it, s.along, if (it.a == n) 0.0 else it.length) }
            fun corner(e: Edge, n: Int) { val i = if (e.a == n) 0 else e.x.lastIndex; back.add(point(e.x[i], e.y[i])) }
            corner(edges[s.edge], n)
            while (via[n] >= 0) {
                val e = edges[via[n]]; val a = if (e.a == n) 0.0 else e.length
                part(e, a, e.length - a); n = if (e.a == n) e.b else e.a; corner(e, n)
            }
            from.filter { f -> edges[f.edge].let { it.a == n || it.b == n } }.minByOrNull { f -> val e = edges[f.edge]; f.off + if (e.a == n) f.along else e.length - f.along }?.let { f ->
                val e = edges[f.edge]; part(e, if (e.a == n) 0.0 else e.length, f.along); back.add(point(f.x, f.y))
            }
            return back.reversed()
        }
    }

    /** [at] noktasından [limit] saniyede yürünebilen duraklar; yol verisi yoksa null. */
    fun near(at: LatLon, limit: Int, stops: List<StopRef>): Map<String, Int>? {
        val far = limit * PACE
        val net = Net(listOf(at), far)
        val start = net.snap(at).ifEmpty { return null }
        net.spread(start, far)
        return stops.mapNotNull { s -> if (meters(at.lat, at.lon, s.lat, s.lon) > far) null else net.reach(net.snap(LatLon(s.lat, s.lon)))?.takeIf { it.first <= far }?.let { s.id to (it.first / PACE).roundToInt() } }.toMap()
    }

    /** İki nokta arası yürüyüş: metre ve çizgi. */
    fun walk(a: LatLon, b: LatLon, limit: Double): Pair<Double, List<LatLon>>? {
        val straight = meters(a.lat, a.lon, b.lat, b.lon)
        if (straight > limit) return null
        val net = Net(listOf(a, b), 300 + straight * 0.5)
        val end = net.snap(b).ifEmpty { return null }
        net.spread(net.snap(a).ifEmpty { return null }, limit, end)
        return net.reach(end)?.takeIf { it.first <= limit }?.let { it.first to listOf(a) + net.line(it) + b }
    }
}
