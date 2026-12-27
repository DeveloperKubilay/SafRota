package com.safrota.app

import java.time.Instant
import kotlin.math.roundToInt

/** Bulunan seçenekleri eler ve sıralar. */

private fun t(iso: String?) = Instant.parse(iso!!).epochSecond
private fun iso(second: Long) = Instant.ofEpochSecond(second).toString()
private val Route.rides get() = legs.filter { it.isRide }
private val Leg.short get() = mode == "bus" && seconds <= 300
private fun gap(a: LegStop, b: LegStop) = meters(a.lat, a.lon, b.lat, b.lon)

fun routeOf(legs: List<Leg>): Route {
    val walks = legs.filter { !it.isRide }; val rides = legs.filter { it.isRide }
    return Route(legs.first().from.time!!, legs.last().to.time!!, (t(legs.last().to.time) - t(legs.first().from.time)).toInt(), maxOf(0, rides.size - 1), walks.sumOf { it.meters }, walks.sumOf { it.seconds }, rides.any { it.approx }, legs)
}

private fun walkLeg(a: LegStop, b: LegStop, start: Long, meters: Double): Leg {
    val s = (meters / PACE).roundToInt()
    return Leg("walk", meters = meters.roundToInt(), seconds = s, from = a.copy(time = iso(start)), to = b.copy(time = iso(start + s)))
}

/** Varışa veya ilk biniş yerine zaten yürüme mesafesindeyken bir iki duraklık otobüs önerilmez. */
fun trimEnds(r: Route, from: LatLon, to: LatLon): Route {
    var legs = r.legs
    val end = LegStop(null, "END", to.lat, to.lon); val start = LegStop(null, "START", from.lat, from.lon)
    r.rides.let { q ->
        if (q.size > 1 && q.last().short) {
            val prev = q[q.size - 2]; val m = gap(prev.to, end) * BEND
            if (m < 600) legs = legs.take(legs.indexOf(prev) + 1) + walkLeg(prev.to, end, t(prev.to.time), m)
        }
    }
    legs.filter { it.isRide }.let { q ->
        if (q.size > 1 && q[0].short) {
            val next = q[1]; val m = gap(start, next.from) * BEND
            val leave = t(next.from.time) - (m / PACE + 60).toLong()
            if (m < 600 && leave >= t(r.start)) legs = listOf(walkLeg(start, next.from, leave, m)) + legs.drop(legs.indexOf(next))
        }
    }
    return if (legs === r.legs) r else routeOf(legs)
}

fun curate(routes: List<Route>, arriveBy: Boolean = false, limit: Int = 6): List<Route> {
    // Aynı hat sırasıyla farklı saatler tek seçenektir; diğer saatler "sonraki" olarak eklenir.
    var list = routes.groupBy { r -> r.rides.joinToString("|") { it.lineId ?: it.line } }.values.map { g ->
        val s = if (arriveBy) g.sortedWith(compareByDescending<Route> { t(it.start) }.thenBy { it.walkMeters })
            else g.sortedWith(compareBy<Route> { t(it.end) }.thenBy { it.walkMeters })
        s[0].copy(next = if (arriveBy) emptyList() else s.drop(1).map { it.start }.filter { t(it) > t(s[0].start) && t(it) - t(s[0].start) < 3 * 3600 }.distinct().sorted().take(4))
    }
    if (list.isEmpty()) return list
    fun cost(r: Route) = if (arriveBy) -t(r.start) else t(r.end)
    val best = list.minOf { cost(it) }; val shortest = list.minOf { it.seconds }
    fun bus(r: Route) = r.legs.any { it.mode == "bus" }
    fun hasRail(r: Route) = r.rides.any { it.mode in setOf("metro", "tram", "train", "ferry") }
    fun hasTrunk(r: Route) = r.rides.any { it.mode != "bus" || metrobus(it.lineId) }
    fun firstLine(r: Route) = r.rides.firstOrNull()?.let { it.lineId ?: it.line }.orEmpty()
    fun discomfort(r: Route) = cost(r) + r.seconds * 0.25 + r.transfers * (if (hasTrunk(r)) 240 else 360) + maxOf(0, r.transfers - 2) * 900 + r.walkSeconds * 0.5 + r.legs.count { it.mode == "bus" && it.seconds <= 180 } * 240
    val reasonable = list.filter { cost(it) - best < maxOf(1800, shortest) && it.seconds < shortest * 2 + 900 }.ifEmpty { list }
    // Raylı sistem / Metrobüs seçenekleri, otobüs biraz daha hızlı olsa da gizlenmez.
    fun spared(a: Route, b: Route) =
        (hasTrunk(b) && !hasTrunk(a) && cost(b) - cost(a) < 1500) ||
            (b.transfers == 0 && !bus(b) && bus(a) && cost(b) - cost(a) < 1500)
    fun beats(a: Route, b: Route) = !spared(a, b) && cost(a) <= cost(b) && a.seconds <= b.seconds + 900 && a.transfers <= b.transfers && a.walkMeters <= b.walkMeters + 50 && (cost(a) < cost(b) || a.transfers < b.transfers || a.walkMeters < b.walkMeters - 50)
    val core = reasonable
        .filter { r -> reasonable.none { it !== r && beats(it, r) } }
        .let { l -> l.filter { r -> l.none { !hasTrunk(r) && it.transfers <= r.transfers - 2 && cost(it) <= cost(r) + 180 && it.walkMeters <= r.walkMeters + 500 } } }
    val diverse = core.toMutableList()
    val sortedAll = reasonable.sortedBy(::discomfort)
    if (diverse.none(::hasRail)) {
        sortedAll.firstOrNull { hasRail(it) && cost(it) - best <= 1500 }?.let { diverse.add(it) }
    }
    if (diverse.size < limit) {
        val seenFirst = diverse.mapTo(HashSet(), ::firstLine)
        for (r in sortedAll) {
            if (diverse.size >= limit) break
            if (cost(r) - best <= 1200 && seenFirst.add(firstLine(r))) diverse.add(r)
        }
    }
    if (diverse.size < limit) {
        val seenCombo = diverse.mapTo(HashSet()) { firstLine(it) to hasRail(it) }
        for (r in sortedAll) {
            if (diverse.size >= limit) break
            if (cost(r) - best <= 1500 && seenCombo.add(firstLine(r) to hasRail(r))) diverse.add(r)
        }
    }
    list = diverse.distinct().sortedBy(::discomfort).take(limit).let { top ->
        if (top.isNotEmpty() && diverse.any(::hasRail) && top.none(::hasRail)) {
            top.dropLast(1) + diverse.filter(::hasRail).minBy(::discomfort)
        } else top
    }
    val why = List(list.size) { ArrayList<String>() }
    fun mark(label: String, value: (Route) -> Long) {
        val min = list.minOf(value); val won = list.indices.filter { value(list[it]) == min }
        if (won.size < list.size) why[won.minBy { list[it].seconds }].add(label)
    }
    mark(if (arriveBy) "En geç çıkış" else "En erken varış") { cost(it) }
    mark("En az aktarma") { it.transfers.toLong() }
    mark("En az yürüme") { it.walkMeters.toLong() }
    return list.mapIndexed { i, r -> r.copy(why = why[i]) }
}

/** Bir şehrin rotası, panoları ve saatleri. */
class Local(val cep: Cep, private val now: () -> Long = System::currentTimeMillis) {
    private fun place(s: Int, time: Int) = LegStop(cep.ids[s], cep.names[s], cep.lat[s], cep.lon[s], cep.iso(time))

    private fun route(x: Cep.Trip, from: LatLon, to: LatLon): Route {
        val legs = ArrayList<Leg>()
        fun walk(a: LegStop, b: LegStop, s: Int) { if (s > 0) legs.add(Leg("walk", meters = (s * PACE).roundToInt(), seconds = s, from = a, to = b)) }
        x.rides.forEachIndexed { i, r ->
            val p = cep.patterns[r.pattern]; val l = cep.lines[p.line]
            val on = place(p.stops[r.a], r.start + p.at[r.a]); val off = place(p.stops[r.b], r.start + p.at[r.b])
            if (i == 0) walk(LegStop(null, "START", from.lat, from.lon, cep.iso(x.leave)), on, x.access)
            else legs.last().let { before ->
                val s = cep.walkBetween(cep.index.getValue(before.to.id!!), p.stops[r.a])
                walk(before.to, on.copy(time = iso(t(before.to.time) + s)), s)
            }
            legs.add(Leg("ride", l.mode, l.short, l.id, l.long, l.color, p.head, l.approx, seconds = p.at[r.b] - p.at[r.a], from = on, to = off, stops = (r.a + 1 until r.b).map { place(p.stops[it], r.start + p.at[it]) }))
        }
        walk(legs.last().to, LegStop(null, "END", to.lat, to.lon, cep.iso(x.arrive)), x.egress)
        return routeOf(legs)
    }

    fun plan(from: LatLon, to: LatLon, time: Long, arriveBy: Boolean, walk: Int?, near: Map<String, Int>? = null, far: Map<String, Int>? = null, street: Int? = null): Plan {
        val limit = (walk ?: 1200).coerceIn(300, 2400)
        val foot = (street ?: cep.onFoot(from, to, 2700))?.let { s ->
            val a = if (arriveBy) cep.second(time) - s else cep.second(time)
            routeOf(listOf(Leg("walk", meters = (s * PACE).roundToInt(), seconds = s, from = LegStop(null, "START", from.lat, from.lon, cep.iso(a)), to = LegStop(null, "END", to.lat, to.lon, cep.iso(a + s)))))
        }
        val candidates = cep.trips(from, to, time, arriveBy, limit, near?.let { cep.measured(it) }, far?.let { cep.measured(it) })
            .map { trimEnds(route(it, from, to), from, to) }
            .filter { !arriveBy || t(it.start) * 1000 > now() - 60_000 }
            // Yürümekten çok daha uzun veya neredeyse aynı mesafeyi yürüyüp daha geç varan dolambaçlı seçenek gösterilmez.
            .let { list ->
                if (foot == null) list
                else list.filter { r ->
                    r.seconds < foot.seconds * 1.4 + 300 &&
                        !(r.walkMeters >= foot.walkMeters * 0.85 && r.seconds >= foot.seconds) &&
                        !(foot.walkMeters <= 1200 && r.seconds > foot.seconds + 180 && r.walkMeters >= foot.walkMeters * 0.6)
                }
            }
        var routes = curate(candidates, arriveBy)
        routes = routes.map { r -> r.copy(legs = r.legs.map { l -> if (l.isRide) l.copy(alts = alternatives(l.from.id!!, l.to.id!!, l.lineId!!)) else l }) }
        return Plan(routes, foot, foot != null && (routes.isEmpty() || foot.seconds <= routes[0].seconds))
    }

    /** [from] durağından [to] yerine durak sayısı; o yöne gitmiyorsa null. */
    private fun hops(p: Cep.Pattern, pos: Int, to: Int) = (pos + 1..p.stops.lastIndex).firstOrNull { cep.same(p.stops[it], to) }?.minus(pos)

    /** Aynı duraktan aynı yere giden öbür hatlar, sık geçen önce. */
    fun alternatives(from: String, to: String, own: String): List<LineBrief> {
        val a = cep.index[from] ?: return emptyList(); val z = cep.index[to] ?: return emptyList()
        val day = Math.floorDiv(cep.second(now()), 86_400)
        val far = HashMap<Int, Int>(); val today = HashMap<Int, Int>()
        val c = cep.calls[a]
        for (k in c.indices step 2) {
            val p = cep.patterns[c[k]]; val h = hops(p, c[k + 1], z) ?: continue
            far.merge(p.line, h, ::minOf)
            today.merge(p.line, p.runs.sumOf { (s, l) -> if (cep.runs(s, day)) l.size else 0 }, Int::plus)
        }
        val most = far.entries.firstOrNull { cep.lines[it.key].id == own }?.value?.let { it * 1.5 + 2 } ?: Double.MAX_VALUE
        return far.keys.filter { cep.lines[it].id != own && today[it]!! >= 10 && far[it]!! <= most }.sortedByDescending { today[it] }.take(6).map { cep.lines[it] }
    }

    fun stop(id: String): StopInfo? = cep.index[id]?.let { s ->
        val on = cep.calls[s].toList().chunked(2).map { cep.patterns[it[0]].line }.distinct().map { cep.lines[it] }
        val order = listOf("metro", "train", "tram", "cable", "ferry", "bus")
        StopInfo(id, cep.names[s], cep.lat[s], cep.lon[s], cep.codes[s], on.minByOrNull { order.indexOf(it.mode).let { idx -> if (idx < 0) order.size else idx } }?.mode ?: "bus", on)
    }

    private fun row(d: Cep.Departure, now: Int): BoardRow {
        val p = cep.patterns[d.pattern]; val l = cep.lines[p.line]
        return BoardRow(l.id, l.short, l.mode, l.color, p.head, cep.iso(d.at), maxOf(0, ((d.at - now) / 60.0).roundToInt()))
    }

    /** Durağa bağlı canlı otobüsler: konumu bilinen aracın önündeki süre, kendi güzergâhının tarifesinden. */
    private fun coming(stop: Int, buses: Map<String, List<Vehicle>>, wanted: (Cep.Pattern, Int) -> Boolean): List<BoardRow> {
        val c = cep.calls[stop]; val out = ArrayList<BoardRow>(); val seen = HashSet<String>()
        for (k in c.indices step 2) {
            val p = cep.patterns[c[k]]; val at = c[k + 1]; val l = cep.lines[p.line]
            if (at == p.stops.lastIndex || !wanted(p, at)) continue
            for (v in buses[l.short].orEmpty()) {
                if (v.near.isEmpty() || v.way != p.code || p.code.isEmpty() || v.id in seen) continue
                val i = (at downTo 0).firstOrNull { cep.codes[p.stops[it]] == v.near } ?: continue
                // İlk durakta bekleyen araç henüz yola çıkmamış olabilir; onun için tarife gösterilir.
                if (i < 1) continue
                val s = maxOf(0, p.at[at] - p.at[i] - (v.ageMs / 1000).toInt())
                if (s > 5400) continue
                seen.add(v.id)
                out.add(BoardRow(l.id, l.short, l.mode, l.color, p.head.ifEmpty { v.head }, Instant.ofEpochMilli(now() + s * 1000L).toString(), (s / 60.0).roundToInt(), at - i, if (v.ageMs > 90_000) "old" else "live"))
            }
        }
        return out
    }

    /** Belediye aracın kaç durak uzakta olduğunu söylüyorsa süre, hattın tarifesinden bulunur. */
    private fun told(stop: Int, list: List<Izmir.Coming>, wanted: (Cep.Pattern, Int) -> Boolean): List<BoardRow> = list.mapNotNull { v ->
        val c = cep.calls[stop]
        val k = (c.indices step 2).firstOrNull { k -> val p = cep.patterns[c[k]]; cep.lines[p.line].let { it.mode == "bus" && it.short == v.line } && v.stopsAway >= 0 && c[k + 1] >= v.stopsAway && c[k + 1] < p.stops.lastIndex && wanted(p, c[k + 1]) } ?: return@mapNotNull null
        val p = cep.patterns[c[k]]; val at = c[k + 1]; val l = cep.lines[p.line]; val s = p.at[at] - p.at[at - v.stopsAway]
        BoardRow(l.id, l.short, l.mode, l.color, p.head, Instant.ofEpochMilli(now() + s * 1000L).toString(), (s / 60.0).roundToInt(), v.stopsAway, "live")
    }

    private fun merge(live: List<BoardRow>, plan: List<BoardRow>): List<BoardRow> {
        // Canlı görünen otobüsün aynı yöndeki tarife satırı tekrar gösterilmez.
        val last = live.filter { it.source == "live" }.groupBy { it.line to fold(it.head) }.mapValues { g -> g.value.maxOf { it.minutes ?: 0 } }
        return (live + plan.filter { it.mode != "bus" || (it.line to fold(it.head)) !in last || it.minutes!! > last.getValue(it.line to fold(it.head)) + 4 }).sortedBy { it.minutes ?: 0 }
    }

    /** [buses]: hat numarası -> konumlar; null ise henüz sorulmadı, hangi hatların sorulacağı ask ile döner. */
    fun board(id: String, buses: Map<String, List<Vehicle>>? = null, coming: List<Izmir.Coming>? = null): Board? {
        val s = cep.index[id] ?: return null
        val now = cep.second(now())
        val rows = cep.departures(s, now, 40).map { row(it, now) }
        val ask = rows.filter { it.mode == "bus" }.map { it.line }.distinct()
        return Board(stop(id)!!, merge(coming(s, buses.orEmpty()) { _, _ -> true } + told(s, coming.orEmpty()) { _, _ -> true }, rows).take(40), if (ask.isEmpty()) "none" else if (buses.isNullOrEmpty() && coming == null) "failed" else "ok", true, if (buses == null && coming == null) ask else emptyList())
    }

    fun arrivals(from: String, to: String, line: String, since: Long?, buses: Map<String, List<Vehicle>>? = null, coming: List<Izmir.Coming>? = null): Arrivals? {
        val a = cep.index[from] ?: return null; val z = cep.index[to] ?: return null
        val own = cep.lines.firstOrNull { it.id == line } ?: return null
        val all = listOf(own) + alternatives(from, to, line)
        val ids = all.map { it.id }.toSet()
        val now = cep.second(now()); val at = maxOf(now, since?.let { cep.second(it) } ?: now)
        val good = { p: Cep.Pattern, i: Int -> cep.lines[p.line].id in ids && hops(p, i, z) != null }
        val rows = cep.departures(a, at, 20, good).map { row(it, now) }
        val soon = at < now + 3600
        val live = if (soon) (coming(a, buses.orEmpty(), good) + told(a, coming.orEmpty(), good)).filter { t(it.at) >= (since ?: 0) / 1000 - 60 } else emptyList()
        val ask = if (soon) all.filter { it.mode == "bus" }.map { it.short } else emptyList()
        return Arrivals(merge(live, rows).take(20), if (ask.isEmpty()) "none" else if (buses.isNullOrEmpty() && coming == null) "failed" else "ok", if (buses == null && coming == null) ask else emptyList())
    }

    /** Hattın bugünkü kalkışları. Servis günü 03:00'te başlar. */
    fun times(l: LineDetail, dir: Int): Times? {
        val d = l.dirs.getOrNull(dir) ?: return null
        if (d.stops.isEmpty()) return Times(emptyList(), l.approx)
        val now = cep.second(now()); val start = Math.floorDiv(now - 3 * 3600, 86_400) * 86_400 + 3 * 3600
        fun from(i: Int): List<String> {
            val s = cep.index[d.stops[i].id] ?: return emptyList()
            return cep.departures(s, start, 2000) { p, _ -> cep.lines[p.line].id == l.id && (p.head == d.head || l.dirs.none { it.head == p.head }) }.filter { it.at < start + 86_400 }.map { clock(cep.iso(it.at)) }.distinct()
        }
        val first = from(0)
        // Bazı günler seferlerin çoğu yolun ortasından başlar (metrobüs garajı gibi): o zaman orta durağın saatleri verilir.
        val mid = d.stops.size / 2
        val other = if (first.size < 20 && d.stops.size > 6) from(mid) else emptyList()
        return if (other.size > first.size * 2 + 3) Times(other, l.approx, d.stops[mid].name) else Times(first, l.approx)
    }

    fun nearest(lat: Double, lon: Double): String? = cep.ids.indices.minByOrNull { meters(lat, lon, cep.lat[it], cep.lon[it]) }?.takeIf { meters(lat, lon, cep.lat[it], cep.lon[it]) < 500 }?.let { "${cep.names[it]} yakını" }

    fun search(q: String, near: LatLon): List<Place> {
        val words = fold(q).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return cep.ids.indices.filter { s -> fold(cep.names[s]).let { n -> words.all { it in n } } }.sortedBy { (if (fold(cep.names[it]).startsWith(words[0])) 0.0 else 3000.0) + meters(near.lat, near.lon, cep.lat[it], cep.lon[it]) }
            .distinctBy { fold(cep.names[it]) }.take(12).map { s -> Place(cep.names[s], cep.lat[s], cep.lon[s], "stop", mode = stop(cep.ids[s])!!.mode) }
    }
}
