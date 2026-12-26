package com.safrota.app

/** Kullanıcının son dakikalardaki yolu; yalnız telefonda tutulur, sunucuya gitmez. */
data class Fix(val lat: Double, val lon: Double, val at: Long)

/** İçinde olabileceği hat ve yönü. [gap]: canlı aracın bana uzaklığı, bilinmiyorsa null. */
data class Aboard(val line: LineDetail, val dir: Int, val gap: Double? = null)

const val TRAIL_MS = 240_000L

/** Yolu uzatır. Saniyede 45 metreden hızlı sıçrama eski ya da hatalı konumdur (açılış, tünel çıkışı): yol baştan başlar. */
fun extend(trail: List<Fix>, p: Fix): List<Fix> {
    val last = trail.lastOrNull() ?: return listOf(p)
    if (meters(last.lat, last.lon, p.lat, p.lon) > 100 + 45.0 * (p.at - last.at) / 1000) return listOf(p)
    return trail.filter { p.at - it.at < TRAIL_MS } + p
}

/** Yürüyenden hızlı ve gerçekten yol almış mı: son dört dakikada en az 500 m, ortalama 9 km/sa üstü. */
fun carried(trail: List<Fix>): Boolean {
    if (trail.size < 5) return false
    val a = trail.first(); val b = trail.last()
    val m = meters(a.lat, a.lon, b.lat, b.lon)
    return m >= 500 && m / ((b.at - a.at) / 1000.0) >= 2.5
}

/** Yol boyunca yanından geçilen duraklar, geçiş sırasıyla. */
fun passed(trail: List<Fix>, stops: List<StopPlace>, within: Double = 60.0): List<StopPlace> {
    val track = Track(trail.map { LatLon(it.lat, it.lon) })
    val box = 0.02
    val b = trail.last()
    return stops.filter { kotlin.math.abs(it.lat - b.lat) < box * 3 && kotlin.math.abs(it.lon - b.lon) < box * 4 }
        .mapNotNull { s -> track.project(s.lat, s.lon)?.takeIf { it.second <= within }?.let { s to it.first } }
        .sortedBy { it.second }.map { it.first }
}

/** Bu yönde sıradaki durak: canlı panosunda bindiğim otobüs "gelmek üzere" görünür. */
fun nextStop(d: Direction, me: Fix): StopRef? {
    val track = Track(decode(d.shape).ifEmpty { d.stops.map { LatLon(it.lat, it.lon) } })
    val here = track.project(me.lat, me.lon)?.first ?: return null
    var last = 0.0
    return d.stops.firstOrNull { x -> last = track.project(x.lat, x.lon, last, early = 25.0)?.first ?: last; last > here + 30 }
}

/** Yolum bu hattın hangi yönüne uyuyor: çizginin üstünde ve hep ileri. Uymuyorsa null. */
fun fits(l: LineDetail, trail: List<Fix>): Int? = l.dirs.indices.firstOrNull { i ->
    val shape = decode(l.dirs[i].shape)
    val far = if (shape.size > 1) 60.0 else 150.0
    val track = Track(shape.ifEmpty { l.dirs[i].stops.map { LatLon(it.lat, it.lon) } })
    val first = trail.first().let { track.project(it.lat, it.lon, early = 25.0) } ?: return@firstOrNull false
    var last = first.first
    var off = if (first.second > far) 1 else 0
    for (p in trail.drop(1)) {
        // Bir sonraki nokta yakın olmalı; hattın aynı yoldan dönüş kısmına atlanmaz.
        val at = track.project(p.lat, p.lon, last - 60, last + 1_500) ?: return@firstOrNull false
        if (at.second > far) off++ else if (at.first < last - 60) return@firstOrNull false else last = maxOf(last, at.first)
    }
    off <= trail.size / 10 && last - first.first >= 400
}

/** Aracın konumu birkaç on saniye eskidir; o andaki kendi yerimle karşılaştırılır. */
fun vehicleGap(v: Vehicle, trail: List<Fix>, now: Long): Double? {
    val at = now - v.ageMs
    if (at < trail.first().at) return null
    val i = trail.indexOfLast { it.at <= at }
    val a = trail[i]; val b = trail.getOrElse(i + 1) { a }
    val t = if (b.at == a.at) 0.0 else (at - a.at).toDouble() / (b.at - a.at)
    return meters(v.lat, v.lon, a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
}

/** Canlı konumu olan hatta yanımda bir aracı aranır; araba süren kişiye boşuna sorulmaz. */
fun aboard(l: LineDetail, trail: List<Fix>, live: List<Vehicle>?, now: Long): Aboard? {
    val dir = fits(l, trail) ?: return null
    if (!l.live) return Aboard(l, dir)
    val head = if (dir == 0) "G" else "D"
    val gap = live.orEmpty().filter { it.dir == null || it.dir == head }.mapNotNull { vehicleGap(it, trail, now) }.minOrNull() ?: return null
    return if (gap <= 200) Aboard(l, dir, gap) else null
}
