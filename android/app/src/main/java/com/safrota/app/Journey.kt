package com.safrota.app

import kotlin.math.max

internal fun stopPlain(name: String): String {
    val trimmed = name.trim()
    val f = fold(trimmed)
    return if (f.endsWith("duragi") || f.endsWith("istasyonu") || f.endsWith("iskelesi") || f.endsWith("terminali") || f.endsWith("otogari")) trimmed else "$trimmed durağı"
}

internal fun stopFrom(name: String): String {
    val trimmed = name.trim()
    val f = fold(trimmed)
    return when {
        f.endsWith("duragi") || f.endsWith("istasyonu") || f.endsWith("otogari") -> "${trimmed}ndan"
        f.endsWith("iskelesi") || f.endsWith("terminali") -> "${trimmed}nden"
        else -> "$trimmed durağından"
    }
}

internal fun stopTo(name: String): String {
    val trimmed = name.trim()
    val f = fold(trimmed)
    return when {
        f.endsWith("duragi") || f.endsWith("istasyonu") || f.endsWith("otogari") -> "${trimmed}na"
        f.endsWith("iskelesi") || f.endsWith("terminali") -> "${trimmed}ne"
        else -> "$trimmed durağına"
    }
}

/** Kullanıcıya bir kez söylenecek uyarı. */
data class Alert(val title: String, val text: String, val urgent: Boolean)

data class JourneyState(
    val leg: Int = 0,
    val riding: Boolean = false,
    /** Binilen hatta inilecek durağa kalan durak sayısı (inilecek durak dahil). */
    val stopsLeft: Int = 0,
    val nextStop: String = "",
    /** Konum alınamadığında (tünel) yer, sefer saatinden tahmin edilir. */
    val estimated: Boolean = false,
    val done: Boolean = false,
)

/**
 * Yolculuk takibi. Android'e bağlı değildir; konum ve saat dışarıdan verilir.
 * Yanlış alarm yerine erken uyarı tercih edilir: durağı kaçırmak daha kötüdür.
 */
class Journey(private val route: Route, private val started: Long = 0L, aboard: Boolean = false) {
    private class Ride(val leg: Leg) {
        val stops = listOf(leg.from) + leg.stops + leg.to
        val track = Track(decode(leg.shape).ifEmpty { stops.map { LatLon(it.lat, it.lon) } })
        val along = DoubleArray(stops.size)
        val times = LongArray(stops.size)
        init {
            var last = 0.0
            stops.forEachIndexed { i, s ->
                along[i] = if (i == 0) 0.0 else if (i == stops.lastIndex) track.length else max(last, track.project(s.lat, s.lon, last)?.first ?: last)
                last = along[i]
            }
            val start = epoch(leg.from.time) ?: 0; val end = epoch(leg.to.time) ?: start
            stops.forEachIndexed { i, s -> times[i] = epoch(s.time) ?: (start + (end - start) * i / max(1, stops.lastIndex)) }
        }
        fun alongAt(now: Long): Double {
            if (now <= times.first()) return 0.0
            for (i in 1 until times.size) if (now < times[i]) {
                val span = max(1L, times[i] - times[i - 1])
                return along[i - 1] + (along[i] - along[i - 1]) * (now - times[i - 1]) / span
            }
            return along.last()
        }
    }

    private val legs = route.legs
    private val rides = legs.map { if (it.isRide) Ride(it) else null }.toTypedArray()
    private val choices = rides.map { listOfNotNull(it) }.toTypedArray() // asıl hat ve yerine binilebilecekler
    private var quick: Pair<Double, Long>? = null // araç hızıyla ilerlemenin başladığı yer
    private var waited: Pair<Double, Long>? = null // durakta son görüldüğü yer
    private var jumped = 0 // duraktan uzağa art arda düşen konum
    private var strayed = 0 // bindiği hattın çizgisinden ayrılıp başka hattınkine uyan art arda konum
    private var progress = 0.0 // gösterilen yer; tahmin olabilir
    private var gps = 0.0 // konumla doğrulanan son yer
    private var guessedFrom = -1 // yalnız saate bakarak geçilen araç adımı; konum gelirse geri dönülür
    private var lastFix = started
    private var assumed = false // yalnız saate bakarak "bindi" sayıldı; konum hâlâ duraktaysa geri alınır
    private var outside = 0 // inilecek durağın çevresinde, hattın dışında art arda gelen konum
    private var atEnd = 0L // hedefin yanında durmaya başlanan an
    private var delay = 0L // gerçek konumdan öğrenilen gecikme; tünelde tahmine eklenir
    private var boarding: Pair<Double, Long>? = null
    private val said = HashSet<String>()
    var state = first().let { if (aboard && legs.firstOrNull()?.isRide == true) it.copy(riding = true, stopsLeft = rides[0]!!.stops.size - 1, nextStop = rides[0]!!.stops[1].name) else it }
        private set

    private fun first() = JourneyState(leg = 0).let { s -> if (legs.isEmpty()) s.copy(done = true) else s }

    /** Bu adımda yerine binilebilecek hatlar. Hangisine binildiği yolundan anlaşılır. */
    fun alternatives(leg: Int, others: List<Leg>) { rides.getOrNull(leg)?.let { choices[leg] = listOf(choices[leg].first()) + others.map { o -> Ride(o) } } }

    /** [speed]: telefonun ölçtüğü hız (m/sn), bilinmiyorsa eksi. */
    fun onLocation(lat: Double, lon: Double, accuracy: Float, now: Long, speed: Float = -1f): List<Alert> {
        if (state.done || accuracy > 120f) return onTick(now)
        if (settled(lat, lon, accuracy, now)) {
            state = JourneyState(leg = legs.lastIndex)
            return advance()
        }
        if (guessedFrom >= 0) {
            // Saat "indin" dedi ama konum hâlâ önceki hattın üzerinde: araç gecikmiş, geri dön.
            val r = rides[guessedFrom]!!
            val p = r.track.project(lat, lon, max(0.0, gps - 150), early = 25.0)
            if (p != null && p.second < 100 && r.track.length - p.first > 400) {
                state = JourneyState(leg = guessedFrom, riding = true)
                guessedFrom = -1
                forget()
                lastFix = now
                gps = max(gps, p.first)
                return move(r, gps, now, false)
            }
            guessedFrom = -1
            gps = 0.0
        }
        val leg = legs[state.leg]
        val ride = rides[state.leg]
        if (ride == null) {
            lastFix = now
            // Yürürken sıradaki araca binilmiş olabilir: aşağıda kontrol edilir.
            if (meters(lat, lon, leg.to.lat, leg.to.lon) < 40) return advance().also { waited = 0.0 to now }
            val upcoming = rides.getOrNull(state.leg + 1) ?: return emptyList()
            val (r, p) = closest(state.leg + 1, lat, lon) ?: run { boarding = null; quick = null; return emptyList() }
            val steady = accuracy <= 50 && moving(p.first, now)
            val fast = accuracy <= 50 && rushing(p.first, speed, now)
            if (!(p.first > 250 && onBoard(upcoming, p.first) && steady) && !(p.first > 80 && fast)) return emptyList()
            val was = snapshot(now)
            advance(); before = was
            return ride(r, p.first, now)
        }
        val toEnd = meters(lat, lon, leg.to.lat, leg.to.lon)
        val length = ride.track.length
        // Halka hatlar son durağın yanından yolun başında da geçer; yolun veya sürenin sonuna gelinmiş olmalı.
        if (state.riding && toEnd < 60 && (length - progress < 1500 || now > ride.times.last() + delay - 180_000)) { lastFix = now; gps = length; return move(ride, length, now, false) }
        // 19F sanılırken 16'ya binilmiş olabilir: yolu öbür hattınkine uyuyorsa ona geçilir.
        if (state.riding && choices[state.leg].size > 1 && accuracy <= 50) {
            val own = ride.track.project(lat, lon, max(0.0, gps - 150), gps + 6000, early = 25.0)?.second ?: 999.0
            val other = if (own < 80) null else choices[state.leg].filter { it !== ride }.mapNotNull { r -> r.track.project(lat, lon, 0.0, early = 25.0)?.takeIf { it.second < 40 }?.let { r to it } }.minByOrNull { it.second.second }
            if (other == null) strayed = 0
            else {
                if (++strayed < 3) return onTick(now)
                strayed = 0; outside = 0; lastFix = now; assumed = false; gps = other.second.first
                rides[state.leg] = other.first
                return move(other.first, gps, now, false)
            }
        }
        // Son durağa az kala konum hattın dışına çıktıysa inilmiştir; sonraki adıma geç.
        // Tek bozuk konum yolculuğu bitirmesin: iyi doğrulukta art arda üç konum gerekir.
        if (state.riding && state.stopsLeft <= 1 && toEnd > 250 && length - gps < 1500 && (ride.track.project(lat, lon, gps)?.second ?: 999.0) > 200) {
            if (accuracy > 50) return onTick(now)
            lastFix = now
            // Hızlı aktarma: kişi sıradaki aracın yolunda ilerliyorsa durağı kaçırmamış, ona binmiştir.
            val to = (state.leg + 1..legs.lastIndex).firstOrNull { rides[it] != null }
            val next = to?.let { rides[it]!! }
            val q = next?.track?.project(lat, lon, 0.0, AHEAD_M)?.takeIf { it.second < 60 && it.first > 250 }
            if (q != null && onBoard(next, q.first) && moving(q.first, now)) {
                while (state.leg < to) advance()
                gps = q.first
                return move(next, q.first, now, false)
            }
            if (++outside < 3) return emptyList()
            val missed = "${state.leg}/in" !in said
            val stop = leg.to.name
            val ended = advance()
            // Son durakta "Hedefine ulaştın" uyarısı hemen üstüne yazılıp bunu susturmasın.
            return if (missed) listOf(Alert("Durağı geçmiş olabilirsin", "${stopFrom(stop)} uzaklaştın. İnmediysen ilk durakta in.", true)) else ended
        }
        outside = 0
        if (assumed) {
            // Saat "kalktı" dedi ama kişi hâlâ biniş durağında: araç gecikmiş, beklemeye dön.
            if (accuracy <= 60 && meters(lat, lon, leg.from.lat, leg.from.lon) < 150) {
                assumed = false; progress = 0.0; gps = 0.0; lastFix = now
                forget()
                delay = max(delay, now - ride.times.first())
                state = JourneyState(leg = state.leg)
                return emptyList()
            }
        }
        // Bindiğini kendisi anlar: araç hızıyla ya da yürüyenden hızlı ilerliyorsa binmiştir. Durağın çevresinde gezinmek saymaz.
        if (!state.riding) closest(state.leg, lat, lon)?.let { (r, q) ->
            lastFix = now
            val steady = accuracy <= 50 && moving(q.first, now)
            val fast = accuracy <= 50 && rushing(q.first, speed, now)
            if (q.first < 150) { waited = q.first to now; jumped = 0; if (!fast) return emptyList() }
            // Metroda konum gelmez: durakta son görüldüğünden beri yürünemeyecek kadar yol almışsa da binmiştir. Kaba konumun tek sıçramasına güvenilmez.
            val far = waited.let { w -> if (w == null) q.first > 800 else (q.first - w.first) * 1000 / max(1L, now - w.second) > 2.0 && q.first > 300 } || q.first > 1500
            jumped = if (far) jumped + 1 else 0
            if (!fast && !steady && !(far && (accuracy <= 50 || jumped >= 2))) return emptyList()
            before = snapshot(now)
            return ride(r, q.first, now)
        }
        // Geri sıçramalara izin verme; ileriye makul bir pencerede bak.
        val p = ride.track.project(lat, lon, max(0.0, gps - 150), max(gps, ride.alongAt(now - delay)) + 6000, early = 25.0)
        if (p == null || p.second > 200) {
            // Tünelde kaba şebeke konumu hattın dışına düşer; tahmini susturmasın.
            if (accuracy <= 30) lastFix = now
            return onTick(now)
        }
        lastFix = now
        if (!state.riding) return emptyList()
        assumed = false
        gps = max(gps, p.first)
        // Tahmin ileri gitmişse gerçek konuma dön ve erken söylenen uyarıları yeniden söylenebilir yap.
        if (state.estimated && gps < progress - 150) forget()
        return move(ride, gps, now, false)
    }

    /**
     * Kişi başka yoldan (yürüyerek, taksiyle) hedefe varmış olabilir. Hedefin yanından geçen araçta
     * yolculuğu bitirmemek için orada bir süre kalması beklenir.
     */
    private fun settled(lat: Double, lon: Double, accuracy: Float, now: Long): Boolean {
        val end = legs.last().to
        val near = legs.last().let { !it.isRide } && accuracy <= 50 && meters(lat, lon, end.lat, end.lon) < 60 &&
            meters(legs.first().from.lat, legs.first().from.lon, end.lat, end.lon) > 300
        if (!near) { atEnd = 0L; return false }
        if (atEnd == 0L) atEnd = now
        return now - atEnd >= SETTLE_MS
    }

    /** Telefon servisi kapatıp yeniden açtıysa kalınan adımdan sürer; konum gelince yer kesinleşir. */
    fun resume(leg: Int, riding: Boolean) {
        val r = rides.getOrNull(leg)
        if (leg !in legs.indices) return
        state = if (riding && r != null) JourneyState(leg, true, r.stops.size - 1, r.stops[1].name) else JourneyState(leg)
    }

    /** Kullanıcı "indim / bindim" dedi. */
    fun next(now: Long): List<Alert> {
        if (state.done) return emptyList()
        before = snapshot(now)
        lastFix = now
        val ride = rides[state.leg]
        return if (ride != null && !state.riding) { gps = 0.0; move(ride, 0.0, now, false) } else advance()
    }

    private fun snapshot(now: Long) = Before(state, progress, gps, delay, HashSet(said), now)
    private class Before(val state: JourneyState, val progress: Double, val gps: Double, val delay: Long, val said: Set<String>, val at: Long)
    private var before: Before? = null

    /** Basılan düğme ya da yanlış algılanan biniş bir dakika içinde geri alınabilir. */
    fun canUndo(now: Long) = before?.let { now - it.at < 60_000 } == true
    fun undo(now: Long) {
        val b = before?.takeIf { canUndo(now) } ?: return
        before = null
        choices[state.leg].firstOrNull()?.let { rides[state.leg] = it }
        choices[b.state.leg].firstOrNull()?.let { rides[b.state.leg] = it }
        state = b.state; progress = b.progress; gps = b.gps; delay = b.delay; lastFix = now
        said.clear(); said += b.said
        boarding = null; quick = null; waited = null; guessedFrom = -1; assumed = false; outside = 0; jumped = 0; strayed = 0
    }

    /** Konum gelmese de çağrılır; tünelde sefer saatiyle ilerler. */
    fun onTick(now: Long): List<Alert> {
        if (state.done) return emptyList()
        val end = epoch(route.end) ?: Long.MAX_VALUE
        if (end < Long.MAX_VALUE && now > end + max(0L, delay) + GIVE_UP_MS) { state = state.copy(done = true, riding = false); return emptyList() }
        if (now - lastFix < SILENT_MS) return emptyList()
        val ride = rides[state.leg]
        if (ride == null) {
            val next = rides.getOrNull(state.leg + 1) ?: return emptyList()
            return if (now > next.times.first() + delay + 60_000) { val g = guessedFrom; val at = gps; advance(); guessedFrom = g; if (g >= 0) gps = at; emptyList() } else emptyList()
        }
        if (!state.riding && now < ride.times.first() + delay + 30_000) return emptyList()
        if (state.riding && state.stopsLeft == 0 && now > ride.times.last() + delay + 120_000 && state.leg < legs.lastIndex) {
            val from = state.leg; val at = gps
            advance(); guessedFrom = from; gps = at
            return emptyList()
        }
        if (!state.riding) assumed = true
        return move(ride, max(progress, ride.alongAt(now - delay)), now, true)
    }

    private fun forget() { said.removeAll { it.startsWith("${state.leg}/") } }

    /** Durağa hattın üzerinden yürüyen kişiyi binmiş sayma: hat yönünde, yürüyüşten hızlı ilerlemeli. */
    private fun moving(along: Double, now: Long): Boolean {
        val b = boarding
        if (b == null || along < b.first || now - b.second > 120_000) { boarding = along to now; return false }
        return along - b.first > 150 && (along - b.first) * 1000 / max(1L, now - b.second) > 2.5
    }

    /** Telefon araç hızı ölçüyor ve hat boyunca ileri gidiliyor: kalkıştan birkaç saniye sonra anlaşılır. */
    private fun rushing(along: Double, speed: Float, now: Long): Boolean {
        if (speed < 4.5f) { quick = null; return false }
        val q = quick
        if (q == null || along < q.first - 20 || now - q.second > 60_000) { quick = along to now; return false }
        return along - q.first > 40
    }

    /** Konumun çizgisine en iyi uyduğu hat. Hatlar aynı yoldan gidiyorsa asıl hat yeğlenir. */
    private fun closest(leg: Int, lat: Double, lon: Double): Pair<Ride, Pair<Double, Double>>? {
        val fit = choices[leg].mapNotNull { r -> r.track.project(lat, lon, 0.0, AHEAD_M, early = 25.0)?.takeIf { it.second < 60 }?.let { r to it } }
        return fit.firstOrNull { it.second.second < 40 && it.first === choices[leg].first() } ?: fit.minByOrNull { it.second.second }
    }

    private fun ride(r: Ride, along: Double, now: Long): List<Alert> {
        rides[state.leg] = r
        lastFix = now; assumed = false; gps = along
        return move(r, along, now, false)
    }

    private fun onBoard(r: Ride, along: Double) = along > r.along.getOrElse(1) { r.track.length } * 0.5 || along > 400

    private fun move(ride: Ride, along: Double, now: Long, estimated: Boolean): List<Alert> {
        progress = along
        if (!estimated) learnDelay(ride, along, now)
        val next = ride.along.indexOfFirst { it > along + ARRIVE_M }.let { if (it < 0) ride.stops.size else it }
        val left = ride.stops.size - next
        val out = ArrayList<Alert>()
        state = state.copy(riding = true, stopsLeft = left, nextStop = ride.stops.getOrNull(next)?.name ?: ride.leg.to.name, estimated = estimated)
        val stop = ride.leg.to.name
        val est = if (estimated) ", tahmini" else ""
        when {
            left == 0 -> {
                say("in", Alert("Bu durakta in", "${stopPlain(stop)}$est.", true), out)
                // Yalnız tahminle yolculuk bitirilmez; konum ya da süre doğrulayınca geçilir.
                if (!estimated) out += advance().takeIf { ride !== rides.last() }.orEmpty()
            }
            left == 1 -> say("1", Alert("Sıradaki durakta in", "$stop$est.", true), out)
            left == 2 && ride.stops.size > 3 -> say("2", Alert("2 durak kaldı", "İneceğin durak: $stop$est.", false), out)
        }
        return out
    }

    private fun learnDelay(ride: Ride, along: Double, now: Long) {
        var lo = ride.times.first(); var hi = ride.times.last()
        while (hi - lo > 5_000) { val mid = (lo + hi) / 2; if (ride.alongAt(mid) < along) lo = mid else hi = mid }
        delay = (now - lo).coerceIn(-600_000, 3_600_000)
    }

    private fun say(key: String, a: Alert, out: MutableList<Alert>) { if (said.add("${state.leg}/$key")) out += a }

    private fun advance(): List<Alert> {
        val next = state.leg + 1
        progress = 0.0; gps = 0.0; boarding = null; quick = null; waited = null; strayed = 0; guessedFrom = -1; assumed = false; outside = 0
        if (next >= legs.size) {
            state = state.copy(done = true, riding = false)
            val dest = legs.last().to.name.takeIf { it != "START" && it != "END" && it.isNotBlank() }
            return listOf(Alert("Hedefine ulaştın", dest ?: "Yolculuk tamamlandı.", false))
        }
        state = JourneyState(leg = next)
        return emptyList()
    }

    companion object {
        const val ARRIVE_M = 60.0
        const val AHEAD_M = 8000.0 // binişin geç fark edilebileceği en uzak yer
        const val SETTLE_MS = 90_000L
        const val SILENT_MS = 45_000L
        const val GIVE_UP_MS = 3_600_000L
    }
}
