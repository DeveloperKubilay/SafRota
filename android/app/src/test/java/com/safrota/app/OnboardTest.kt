package com.safrota.app

import org.junit.Assert.*
import org.junit.Test

class OnboardTest {
    // Kuzeye giden 5 km'lik yol, 500 m'de bir durak; dönüş yönü aynı yoldan.
    private val stops = (0..10).map { StopRef("s$it", "Durak $it", 41.0 + it * 500 / 111_195.0, 29.0) }
    private fun dir(l: List<StopRef>, head: String) = Direction(head, encode(l.map { LatLon(it.lat, it.lon) }), l)
    private val line = LineDetail("L", "19F", live = true, dirs = listOf(dir(stops, "Kuzey"), dir(stops.reversed(), "Güney")))
    private fun trail(speed: Double, from: Double = 600.0, east: Double = 0.0, back: Boolean = false) = (0..30).map {
        val m = from + (if (back) -1 else 1) * it * 5 * speed
        Fix(41.0 + m / 111_195.0, 29.0 + east / (111_195.0 * Math.cos(Math.toRadians(41.0))), 1_000_000L + it * 5_000)
    }
    private val now = 1_000_000L + 150_000

    @Test fun `yuruyen kisi otobuste sayilmaz`() {
        assertFalse(carried(trail(1.4)))
        assertTrue(carried(trail(7.0)))
        assertFalse(carried(trail(7.0).take(4)))
    }
    @Test fun `eski konum yolu bozmaz`() {
        val old = listOf(Fix(41.2, 29.2, 995_000L))
        assertEquals(1, extend(old, trail(7.0).first()).size)
        assertEquals(31, trail(7.0).fold(old) { t, p -> extend(t, p) }.size)
    }
    @Test fun `yon gidisten anlasilir`() {
        assertEquals(0, fits(line, trail(7.0)))
        assertEquals(1, fits(line, trail(7.0, from = 4_000.0, back = true)))
        assertNull(fits(line, trail(7.0, east = 200.0)))
    }
    @Test fun `canli arac eski konumuyla eslesir`() {
        // Araç 40 sn önceki yerinde görünür: o an ben de oradaydım.
        val there = 600 + 110 * 7.0
        fun v(m: Double, dir: String = "G") = listOf(Vehicle("a", 41.0 + m / 111_195.0, 29.0, dir, ageMs = 40_000))
        val a = aboard(line, trail(7.0), v(there + 30), now)
        assertEquals(0, a!!.dir); assertEquals(30.0, a.gap!!, 3.0)
        assertNull(aboard(line, trail(7.0), v(there + 600), now)) // yanımda bu hattın otobüsü yok: araba sürüyorum
        assertNull(aboard(line, trail(7.0), v(there, "D"), now))
        assertNull(aboard(line, trail(7.0), null, now))
        assertNotNull(aboard(line.copy(live = false), trail(7.0), null, now))
    }
    @Test fun `gecilen ve ondeki duraklar`() {
        val s = stops.map { StopPlace(it.id, it.name, it.lat, it.lon, "bus", "", "") }
        assertEquals(listOf("s2", "s3"), passed(trail(7.0), s).map { it.id }) // 600-1650 m
        assertEquals("s4", nextStop(line.dirs[0], trail(7.0).last())!!.id)
        assertEquals("s3", nextStop(line.dirs[1], trail(7.0).last())!!.id)
    }
}
