package com.safrota.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

class CepTest {
    private val cep by lazy { File("src/main/assets/cep/istanbul.cep").inputStream().use { Cep(it) } }
    /** Dosyanın ikinci günü, İstanbul saatiyle. */
    private fun at(hour: Int, minute: Int = 0) = Instant.ofEpochSecond((cep.firstDay + 1) * 86_400L - 10_800 + hour * 3600 + minute * 60).toEpochMilli()
    private val kuyubasi = LatLon(40.9861, 29.0480); private val altunizade = LatLon(41.0235, 29.0466); private val taksim = LatLon(41.0370, 28.9850)

    @Test fun `seferler ucu ucuna uyar`() {
        val plan = Local(cep) { at(9) }.plan(kuyubasi, altunizade, at(9), false, null)
        assertTrue(plan.routes.isNotEmpty())
        for (r in plan.routes) {
            assertTrue(epoch(r.start)!! >= at(9))
            r.legs.zipWithNext { a, b -> assertTrue("${a.to.time} ${b.from.time}", epoch(a.to.time)!! <= epoch(b.from.time)!!) }
            for (l in r.legs) if (l.isRide) assertTrue(l.lineId != null && l.from.id != l.to.id && l.seconds > 0)
        }
    }

    @Test fun `varis saatine yetisir`() {
        val plan = Local(cep) { at(7) }.plan(kuyubasi, taksim, at(10), true, null)
        assertTrue(plan.routes.isNotEmpty() && plan.routes.all { epoch(it.end)!! <= at(10) })
    }

    @Test fun `halicin karsisina yurunmez`() {
        val s = cep.onFoot(LatLon(41.0330, 28.9385), LatLon(41.0395, 28.9490), 2700) // Ayvansaray - Hasköy: kuş uçuşu 1,1 km, arada su
        assertTrue("$s", s == null || s > 1500)
    }

    @Test fun `pano ve canli otobus`() {
        val l = Local(cep) { at(9) }
        val p = cep.patterns.first { cep.lines[it.line].short == "19F" && it.stops.size > 12 && it.code.isNotEmpty() && it.runs.any { r -> cep.runs(r.first, 1) } }
        val id = cep.ids[p.stops[10]]
        val b = l.board(id)!!
        assertTrue("19F" in b.ask && b.rows.isNotEmpty() && b.live == "failed" && b.rows.all { it.source == "schedule" })
        val bus = Vehicle("A1", 0.0, 0.0, way = p.code, near = cep.codes[p.stops[7]], ageMs = 20_000)
        val lit = l.board(id, mapOf("19F" to listOf(bus)))!!
        val row = lit.rows.single { it.source == "live" }
        assertEquals(3, row.stopsAway); assertEquals("ok", lit.live)
        assertEquals((p.at[10] - p.at[7] - 20) / 60.0, row.minutes!!.toDouble(), 0.51)
        assertTrue(l.arrivals(id, cep.ids[p.stops[11]], cep.lines[p.line].id, null, mapOf("19F" to listOf(bus)))!!.rows.any { it.source == "live" })
    }

    @Test fun `gece yarisindan sonra dunun seferleri de gorunur`() {
        // İETT 05:17 kalkışını önceki günün 29:17'si olarak yazar.
        val night = at(4, 45)
        val late = cep.patterns.indices.first { p -> cep.patterns[p].runs.any { (s, l) -> cep.runs(s, 0) && l.any { it > 86_400 + 5 * 3600 } } }
        assertTrue(cep.starts(late, 1).any { it in 86_400 + 5 * 3600 until 86_400 + 7 * 3600 })
        assertTrue(Local(cep) { night }.board(cep.ids[cep.patterns[late].stops[0]])!!.rows.any { (it.minutes ?: 999) < 140 })
    }

    @Test fun `butun sehirler okunur`() {
        for (f in File("src/main/assets/cep").listFiles()!!.filter { it.extension == "cep" }) f.inputStream().use { assertTrue(f.name, Cep(it).patterns.isNotEmpty()) }
    }

    @Test fun `bos arama cokmeden bos liste doner`() {
        assertTrue(Local(cep) { at(9) }.search("   ", kuyubasi).isEmpty())
    }

    @Test fun `birden fazla koridor ve rayli secenek sunar`() {
        val plan = Local(cep) { at(9) }.plan(kuyubasi, taksim, at(9), false, null)
        assertTrue("Expected >= 3 routes, got ${plan.routes.size}", plan.routes.size >= 3)
        val seqs = plan.routes.map { r -> r.legs.filter { it.isRide }.joinToString("|") { it.lineId ?: it.line } }
        assertEquals(seqs.size, seqs.toSet().size)
        val firstLine = plan.routes.first().legs.first { it.isRide }.line
        assertTrue(plan.routes.any { it.legs.first { l -> l.isRide }.line != firstLine })
        assertTrue(plan.routes.any { r -> r.legs.any { it.isRide && it.mode in setOf("metro", "train", "tram", "ferry") } })
    }
}
