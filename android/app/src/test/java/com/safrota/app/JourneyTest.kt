package com.safrota.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class JourneyTest {
    private val t0 = Instant.parse("2026-12-22T05:00:00Z").toEpochMilli()
    private fun iso(min: Double) = Instant.ofEpochMilli(t0 + (min * 60_000).toLong()).toString()
    private fun lon(km: Double) = 29.0 + km / (111.195 * Math.cos(Math.toRadians(41.0)))
    private fun stop(name: String, km: Double, min: Double) = LegStop(name, name, 41.0, lon(km), iso(min))

    /** 300 m yürü, 5 km'de 6 duraklı otobüs, 200 m yürü. */
    private val ride = Leg("ride", mode = "bus", line = "34G", from = stop("A", 0.3, 5.0), to = stop("F", 5.3, 15.0),
        stops = listOf(stop("B", 1.3, 7.0), stop("C", 2.3, 9.0), stop("D", 3.3, 11.0), stop("E", 4.3, 13.0)))
    private val route = Route(iso(0.0), iso(18.0), 1080, legs = listOf(
        Leg("walk", from = stop("START", 0.0, 0.0), to = stop("A", 0.3, 4.0)), ride, Leg("walk", from = stop("F", 5.3, 15.0), to = stop("END", 5.5, 18.0)),
    ))

    private fun Journey.at(km: Double, min: Double, off: Double = 0.0, acc: Float = 10f) = onLocation(41.0 + off / 111_195, lon(km), acc, t0 + (min * 60_000).toLong())

    @Test fun `normal yolculukta uyarilar sirayla ve bir kez gelir`() {
        val j = Journey(route)
        val said = ArrayList<String>()
        var km = 0.0; var min = 0.0
        while (km <= 5.5) { said += j.at(km, min).map { it.title }; km += 0.05; min += 0.1 }
        assertEquals(listOf("2 durak kaldı", "Sıradaki durakta in", "Bu durakta in", "Hedefine ulaştın"), said)
        assertTrue(j.state.done)
    }

    @Test fun `tunelde sefer saatiyle tahmin edilir ve oyle denir`() {
        val j = Journey(route)
        j.at(0.29, 4.0)
        val said = ArrayList<Alert>()
        var min = 5.0
        while (min < 16) { said += j.onTick(t0 + (min * 60_000).toLong()); min += 0.25 }
        assertEquals(listOf("2 durak kaldı", "Sıradaki durakta in", "Bu durakta in"), said.map { it.title })
        assertTrue(said.all { "tahmin" in it.text })
    }

    @Test fun `gecikme tuneldeki tahmine eklenir`() {
        val j = Journey(route)
        j.at(0.29, 4.0)
        j.at(1.3, 17.0) // B durağına 10 dk geç vardı
        j.at(1.8, 18.0)
        assertTrue(j.onTick(t0 + 19 * 60_000L).isEmpty())
        assertEquals(3, j.state.stopsLeft.coerceAtMost(3))
        assertFalse(j.state.done)
    }

    @Test fun `durakta beklerken ve kotu konumda uyari gelmez`() {
        val j = Journey(route)
        j.at(0.29, 4.0)
        assertTrue(j.at(0.32, 5.0).isEmpty())
        assertFalse(j.state.riding)
        assertTrue(j.at(5.3, 5.2, acc = 900f).isEmpty())
        assertFalse(j.state.done)
    }

    @Test fun `hattan uzaktaki konum ilerletmez`() {
        val j = Journey(route)
        j.at(0.29, 4.0); j.at(1.0, 6.0)
        j.at(4.5, 6.2, off = 900.0)
        assertTrue(j.state.stopsLeft >= 4)
    }

    @Test fun `son durak kacirilinca uyari vardin ile ezilmez`() {
        val j = Journey(route.copy(legs = route.legs.filter { it.isRide }.take(1)))
        j.at(0.29, 4.0); j.at(1.3, 7.0); j.at(3.3, 11.0); j.at(4.6, 13.5)
        j.at(5.3, 15.5, off = 400.0); j.at(5.3, 15.6, off = 420.0)
        assertEquals(listOf("Durağı geçmiş olabilirsin"), j.at(5.3, 15.7, off = 440.0).map { it.title })
        assertTrue(j.state.done)
    }

    @Test fun `durak iki konum arasinda gecilirse takip takilmaz`() {
        val j = Journey(route)
        j.at(0.29, 4.0); j.at(1.3, 7.0); j.at(3.3, 11.0); j.at(4.6, 13.5)
        assertEquals(1, j.state.stopsLeft)
        j.at(5.3, 15.5, off = 400.0); j.at(5.3, 15.6, off = 420.0)
        assertEquals(1, j.state.leg) // tek tük bozuk konum indirmez
        assertEquals(listOf("Durağı geçmiş olabilirsin"), j.at(5.3, 15.7, off = 440.0).map { it.title })
        assertEquals(2, j.state.leg)
        assertFalse(j.state.riding)
    }

    @Test fun `yeniden acilan takip kaldigi yerden surer`() {
        val j = Journey(route, t0 + 10 * 60_000L)
        j.resume(1, true)
        assertTrue(j.state.riding)
        assertEquals(listOf("2 durak kaldı"), j.at(3.3, 11.0).map { it.title })
        assertEquals(listOf("Bu durakta in"), j.at(5.28, 15.0).map { it.title })
    }

    private fun Journey.drive(km: Double, sec: Double, speed: Float, off: Double = 0.0) = onLocation(41.0 + off / 111_195, lon(km), 10f, t0 + (sec * 1000).toLong(), speed)

    @Test fun `otobuse binildigini saniyeler icinde kendisi anlar`() {
        val j = Journey(route, t0)
        j.drive(0.29, 240.0, 1.2f)
        for (i in 0..10) j.drive(0.30, 244.0 + i * 4, 0f) // durakta bekliyor
        assertFalse(j.state.riding)
        var sec = 290.0; var km = 0.30
        while (!j.state.riding && sec < 400) { km += 0.028; sec += 4; j.drive(km, sec, 7f) }
        assertTrue(j.state.riding)
        assertTrue("${sec - 290} sn sürdü", sec - 290 <= 16)
        assertEquals("B", j.state.nextStop)
        assertTrue(j.canUndo(t0 + (sec * 1000).toLong()))
        j.undo(t0 + (sec * 1000).toLong())
        assertFalse(j.state.riding)
    }

    @Test fun `durak cevresinde ve hat boyunca yurumek binmek sayilmaz`() {
        val j = Journey(route, t0)
        j.drive(0.29, 240.0, 1.2f)
        for (i in 0..150) j.drive(0.30 + i * 0.0052, 244.0 + i * 4, 1.3f) // 800 m, yürüme hızında
        assertFalse(j.state.riding)
    }

    @Test fun `yerine binilen hattin yolu ayrilinca o hatta gecer`() {
        // 16 aynı duraktan kalkar, 1 km sonra kuzeyden dolaşıp aynı durağa gelir.
        val alt = ride.copy(line = "16", stops = listOf(LegStop("B", "B", 41.0, lon(1.3)), LegStop("Y", "Y", 41.0 + 800 / 111_195.0, lon(1.3)), LegStop("Z", "Z", 41.0 + 800 / 111_195.0, lon(5.3))))
        val j = Journey(route, t0)
        j.alternatives(1, listOf(alt))
        j.drive(0.29, 240.0, 1f)
        for (i in 1..12) j.drive(0.3 + i * 0.08, 300.0 + i * 10, 8f)
        assertTrue(j.state.riding)
        for (i in 1..9) j.drive(1.3, 430.0 + i * 10, 8f, off = i * 80.0)
        assertEquals("Y", j.state.nextStop) // sapaktan 720 m sonra, Y 800. metrede
        assertEquals(3, j.state.stopsLeft)
    }

    @Test fun `yolu erken ayrilan hatta binildigi de anlasilir`() {
        val alt = ride.copy(line = "16", stops = listOf(LegStop("Y", "Y", 41.0 + 3000 / 111_195.0, lon(0.3)), LegStop("Z", "Z", 41.0 + 3000 / 111_195.0, lon(5.3))))
        val j = Journey(route, t0)
        j.alternatives(1, listOf(alt))
        j.drive(0.29, 240.0, 0f)
        for (i in 6..12) j.drive(0.3, 300.0 + i * 10, 8f, off = i * 80.0) // 19F yolundan 200 m'den uzakta
        assertTrue(j.state.riding); assertEquals("Y", j.state.nextStop)
    }

    @Test fun `kaba konumun tek sicramasi binmek sayilmaz`() {
        val j = Journey(route, t0)
        j.drive(0.29, 240.0, 0f); j.drive(0.3, 244.0, 0f)
        j.at(0.7, 4.2, acc = 100f)
        assertFalse(j.state.riding)
        j.drive(0.3, 256.0, 0f)
        assertFalse(j.state.riding)
    }

    @Test fun `baska hat ayni adimi yapabiliyorsa yolu ondan alinir`() {
        fun ref(id: String, km: Double) = StopRef(id, id, 41.0, lon(km))
        val l = LineDetail("istanbul-iett:bus:16", "16", dirs = listOf(
            Direction("Geri", stops = listOf(ref("F", 5.3), ref("A", 0.3))),
            Direction("İleri", encode(listOf(LatLon(41.0, lon(0.0)), LatLon(41.0, lon(3.0)), LatLon(41.0, lon(8.0)))), listOf(ref("0", 0.0), ref("A", 0.3), ref("M", 3.0), ref("F", 5.3), ref("X", 8.0))),
        ))
        val leg = ride.by(l)!!
        assertEquals("16", leg.line); assertEquals(listOf("M"), leg.stops.map { it.name })
        assertEquals(5000.0, Track(decode(leg.shape)).length, 30.0)
        assertEquals(null, ride.by(l.copy(dirs = l.dirs.take(1))))
        assertEquals("34G", ride.anyLine())
        assertEquals("34G, 16 ya da 14", ride.copy(alts = listOf(LineBrief("a", "16"), LineBrief("b", "14"), LineBrief("c", "9"))).anyLine())
        assertEquals("Metrobüs", ride.copy(lineId = "istanbul-iett:bus:34G").anyLine())
    }

    @Test fun `ayni hattin kalkislari tek satirda toplanir`() {
        fun row(line: String, head: String, m: Int) = BoardRow(lineId = line, line = line, head = head, minutes = m)
        val r = merged(listOf(row("M4", "Gebze", 1), row("19F", "Kadıköy", 3), row("M4", "Gebze", 6), row("M4", "Kadıköy", 7)))
        assertEquals(listOf(1, 3, 7), r.map { it.first.minutes })
        assertEquals(listOf(6), r[0].second.map { it.minutes })
    }

    @Test fun `hizli aktarmada ikinci araca gecer`() {
        // A'dan doğuya giden hat F'de biter; ikinci hat F'den kuzeye gider.
        fun up(name: String, km: Double, min: Double) = LegStop(name, name, 41.0 + km / 111.195, lon(5.3), iso(min))
        val second = Leg("ride", mode = "train", line = "M", from = up("F2", 0.0, 16.0), to = up("K", 6.0, 24.0), stops = listOf(up("G", 2.0, 19.0), up("H", 4.0, 21.0)))
        val j = Journey(Route(iso(0.0), iso(24.0), 1440, legs = listOf(ride, Leg("walk", from = ride.to, to = second.from), second)), t0)
        j.at(1.3, 7.0); j.at(3.3, 11.0); j.at(4.6, 13.5)
        assertTrue(j.at(5.3, 16.5, off = 500.0).isEmpty())
        j.at(5.3, 17.0, off = 1200.0)
        assertEquals(2, j.state.leg); assertTrue(j.state.riding)
        assertEquals("G", j.state.nextStop)
    }

    @Test fun `hedefe baska yoldan varan kisinin yolculugu biter`() {
        // Duraktan (F, 5.3 km) önce inip 320 m uzaktaki hedefe yürüyor; durağa hiç uğramıyor.
        val end = LegStop("END", "END", 41.0 + 320 / 111_195.0, lon(5.3), iso(20.0))
        val j = Journey(Route(iso(0.0), iso(20.0), 1200, legs = listOf(ride, Leg("walk", from = ride.to, to = end))), t0)
        j.at(1.3, 7.0); j.at(3.3, 11.0); j.at(4.6, 13.0)
        assertEquals(1, j.state.stopsLeft)
        assertTrue(j.at(5.3, 18.0, off = 320.0).none { it.title == "Hedefine ulaştın" })
        j.at(5.3, 19.0, off = 320.0)
        val said = j.at(5.3, 19.6, off = 320.0).map { it.title }
        assertTrue(j.state.done)
        assertEquals(listOf("Hedefine ulaştın"), said)
    }

    @Test fun `hedefin yanindan gecen arac yolculugu bitirmez`() {
        val end = LegStop("END", "END", 41.0, lon(4.8), iso(20.0))
        val j = Journey(Route(iso(0.0), iso(20.0), 1200, legs = listOf(ride, Leg("walk", from = ride.to, to = end))), t0)
        j.at(1.3, 7.0); j.at(4.3, 13.0)
        j.at(4.8, 14.0); j.at(4.82, 14.7) // hedefin önünde kısa trafik
        assertFalse(j.state.done)
        assertEquals(listOf("Bu durakta in"), j.at(5.28, 15.6).map { it.title })
    }

    @Test fun `tek bozuk konum yolculugu bitirmez`() {
        val j = Journey(route)
        j.at(0.29, 4.0); j.at(1.3, 7.0); j.at(3.3, 11.0); j.at(4.6, 13.5)
        assertTrue(j.at(5.0, 14.0, off = 500.0).isEmpty())
        assertTrue(j.at(5.0, 14.1, off = 500.0, acc = 100f).isEmpty())
        assertEquals(listOf("Bu durakta in"), j.at(5.28, 15.0).map { it.title })
    }

    @Test fun `geciken otobusu beklerken saat bindirmez`() {
        val j = Journey(route, t0)
        j.at(0.29, 4.0)
        j.onTick(t0 + 7 * 60_000L) // konum sustu, saat "kalktı" dedi
        assertTrue(j.state.riding)
        j.at(0.31, 7.5) // hâlâ durakta
        assertFalse(j.state.riding)
        assertEquals(1, j.state.leg)
        assertTrue(j.onTick(t0 + 8 * 60_000L).isEmpty())
        j.at(1.3, 12.0)
        assertTrue(j.state.riding)
    }

    @Test fun `otobusteyken baslayan yolculuk beklemez ve geri alinir`() {
        val j = Journey(route.copy(legs = listOf(ride)), t0, aboard = true)
        assertTrue(j.state.riding); assertEquals(5, j.state.stopsLeft)
        j.next(t0); assertTrue(j.state.done)
        assertTrue(j.canUndo(t0 + 5_000)); j.undo(t0 + 5_000)
        assertTrue(j.state.riding); assertFalse(j.state.done)
        assertFalse(j.canUndo(t0 + 5_000))
    }

    @Test fun `gec kalan arac tahmini geri aldirir ve uyarilar yeniden gelir`() {
        val j = Journey(route)
        j.at(0.29, 4.0); j.at(1.3, 7.0)
        var min = 8.0
        while (min < 14) { j.onTick(t0 + (min * 60_000).toLong()); min += 0.25 }
        assertEquals(1, j.state.stopsLeft)
        j.at(1.8, 14.2) // araç tünelde beklemiş
        assertEquals(4, j.state.stopsLeft); assertFalse(j.state.estimated)
        val said = ArrayList<String>()
        var km = 1.8; min = 14.2
        while (km <= 5.3) { said += j.at(km, min).map { it.title }; km += 0.05; min += 0.1 }
        assertEquals(listOf("2 durak kaldı", "Sıradaki durakta in", "Bu durakta in"), said)
    }

    @Test fun `saat indin dese de konum hattaysa yolculuk surer`() {
        val j = Journey(route)
        j.at(0.29, 4.0); j.at(1.3, 7.0)
        var min = 8.0
        while (min < 18) { j.onTick(t0 + (min * 60_000).toLong()); min += 0.25 }
        assertEquals(2, j.state.leg)
        j.at(3.4, 18.2)
        assertEquals(1, j.state.leg); assertTrue(j.state.riding); assertEquals(2, j.state.stopsLeft)
    }

    @Test fun `tunelde hattan uzak kaba konum tahmini susturmaz`() {
        val j = Journey(route)
        j.at(0.29, 4.0)
        var min = 5.0
        while (min < 13.5) { j.at(2.0, min, off = 700.0, acc = 100f); min += 0.25 }
        assertEquals(1, j.state.stopsLeft); assertTrue(j.state.estimated)
    }

    @Test fun `hat boyunca yuruyen binmis sayilmaz`() {
        val j = Journey(route)
        var min = 0.0; var km = 1.5
        while (km > 0.8) { j.at(km, min); km -= 0.04; min += 0.5 }
        while (km < 1.3) { j.at(km, min); km += 0.04; min += 0.5 }
        assertEquals(0, j.state.leg)
        while (km < 1.9) { j.at(km, min); km += 0.05; min += 0.1 }
        assertEquals(1, j.state.leg); assertTrue(j.state.riding)
    }

    @Test fun `halka hat son duragin yanindan basta gecince indirmez`() {
        fun p(name: String, x: Double, y: Double, min: Double) = LegStop(name, name, 41.0 + y / 111.195, lon(x), iso(min))
        val loop = Leg("ride", mode = "bus", line = "R", from = p("A", 0.0, 0.0, 0.0), to = p("F", 1.0, 0.03, 20.0),
            stops = listOf(p("B", 2.0, 0.0, 5.0), p("C", 2.0, 2.0, 10.0), p("D", 1.0, 2.0, 14.0)))
        val j = Journey(Route(iso(0.0), iso(20.0), 1200, legs = listOf(loop)))
        var x = 0.0; var min = 0.0
        while (x < 1.9) { assertTrue(j.at(x, min).none { it.title == "Bu durakta in" }); x += 0.1; min += 0.25 }
        assertTrue(j.state.stopsLeft >= 4)
    }

    @Test fun `hat ekranindan baslatilan yolculuk uyarir`() {
        val stops = (0..6).map { StopRef("s$it", "S$it", 41.0, lon(it.toDouble())) }
        val shape = encode((0..60).map { LatLon(41.0, lon(it / 10.0)) })
        assertEquals(61, decode(shape).size)
        val r = rideOn(LineDetail("x", "M1", mode = "metro"), Direction("S6", shape, stops), 1, 5, t0)
        assertEquals(listOf("S1", "S5"), listOf(r.legs[0].from.name, r.legs[0].to.name)); assertEquals(3, r.legs[0].stops.size)
        val j = Journey(r); val said = ArrayList<String>()
        var km = 1.0; var min = 0.0
        while (km <= 5.0) { said += j.at(km, min).map { it.title }; km += 0.1; min += 0.2 }
        assertEquals(listOf("2 durak kaldı", "Sıradaki durakta in", "Bu durakta in"), said)
        assertTrue(j.state.done)
    }

    @Test fun `duraga gelen en yakin otobus secilir`() {
        val stops = (0..6).map { StopRef("s$it", "S$it", 41.0, lon(it.toDouble())) }
        val d = Direction("S6", encode((0..60).map { LatLon(41.0, lon(it / 10.0)) }), stops)
        val me = LatLon(41.002, lon(4.0))
        fun bus(id: String, km: Double, dir: String?) = Vehicle(id, 41.0, lon(km), dir)
        val all = listOf(bus("uzak", 1.0, "G"), bus("yakin", 2.5, "G"), bus("gecmis", 4.5, "G"), bus("ters", 3.9, "D"), bus("garaj", 0.0, "G"))
        val a = approaching(d, 0, all, me, null)!!
        assertEquals("yakin", a.vehicle.id); assertEquals("S4", a.stop.name); assertEquals(2, a.stopsAway); assertEquals(5, a.minutes); assertEquals(10, a.nextMinutes)
        assertTrue(approaching(d, 0, all, me, null, follow = "gecmis")!!.stopsAway < 0)
        assertTrue(approaching(d, 0, all, LatLon(41.3, lon(4.0)), null) == null)
        // Yönü yazmayan araç, ilerleyişinden tanınır.
        val l = LineDetail("x", "19F", dirs = listOf(d))
        assertEquals(listOf("G", "D", null), withDirections(l, listOf(bus("a", 2.2, null), bus("b", 2.8, null), bus("c", 3.0, null)), listOf(bus("a", 2.0, null), bus("b", 3.0, null))).map { it.dir })
    }

    @Test fun `elle sonraki adima gecilir`() {
        val j = Journey(route)
        j.next(t0); assertEquals(1, j.state.leg); assertFalse(j.state.riding)
        j.next(t0); assertTrue(j.state.riding); assertEquals(5, j.state.stopsLeft)
        j.next(t0); assertEquals(2, j.state.leg)
        j.next(t0); assertTrue(j.state.done)
    }

    @Test fun `varista END yazmaz`() {
        val j = Journey(route.copy(legs = listOf(route.legs.last())))
        assertEquals("Yolculuk tamamlandı.", j.at(5.5, 3.0).single().text)
    }

    @Test fun `varista hedef adi cift ulasildi yazmadan doner`() {
        val end = LegStop("kadikoy", "Kadıköy", 41.0, lon(5.5), iso(3.0))
        val leg = Leg("walk", from = stop("F", 5.3, 0.0), to = end)
        val j = Journey(route.copy(legs = listOf(leg)))
        j.at(5.3, 0.0)
        val a = j.at(5.5, 3.0).single()
        assertEquals("Hedefine ulaştın", a.title)
        assertEquals("Kadıköy", a.text)
    }

    @Test fun `yalniz yuruyus rotasi biter`() {
        val j = Journey(route.copy(legs = listOf(route.legs.last())))
        j.at(5.3, 0.0)
        assertEquals("Hedefine ulaştın", j.at(5.5, 3.0).single().title)
    }

    @Test fun `metrobus turuncu ve ardisik otobus aktarmalari farkli renktedir`() {
        assertEquals("#E67E00", lineHex("", "bus", "istanbul-iett:bus:34G"))
        assertEquals("#1C45C2", lineHex("", "bus", "istanbul-iett:bus:16F"))
        val bus1 = Leg("ride", mode = "bus", line = "16F", lineId = "istanbul-iett:bus:16F", from = stop("A", 0.0, 0.0), to = stop("B", 1.0, 5.0))
        val bus2 = Leg("ride", mode = "bus", line = "19F", lineId = "istanbul-iett:bus:19F", from = stop("B", 1.0, 6.0), to = stop("C", 2.0, 12.0))
        val r = Route(iso(0.0), iso(12.0), 720, legs = listOf(bus1, bus2))
        assertTrue(legHex(r, 0) != legHex(r, 1))
    }

    @Test fun `negatif kalan durak sayisi elenir`() {
        val raw = """[{"KalanDurakSayisi":-1,"HatNumarasi":"10"},{"KalanDurakSayisi":2,"HatNumarasi":"10"}]"""
        val list = parseIzmirComing(raw)
        assertEquals(1, list.size)
        assertEquals(2, list[0].stopsAway)
    }

    @Test fun `arriveBy etiketleri en gec cikis olarak secilir`() {
        val a = Route(iso(0.0), iso(25.0), 1500, transfers = 0, legs = listOf(ride.copy(lineId = "l1", line = "19F")))
        val b = Route(iso(10.0), iso(30.0), 1200, transfers = 1, legs = listOf(ride.copy(lineId = "l2", line = "16F")))
        val picked = curate(listOf(a, b), arriveBy = true)
        assertEquals(2, picked.size)
        assertTrue(picked.any { "En geç çıkış" in it.why })
        assertTrue(picked.none { "En erken varış" in it.why })
    }

    @Test fun `withDirections ayri donus koridorundaki araci tanir ve yonu korur`() {
        val gStops = listOf(StopRef("g0", "G0", 41.0, lon(0.0)), StopRef("g1", "G1", 41.0, lon(2.0)))
        val dStops = listOf(StopRef("d0", "D0", 41.0 + 400 / 111_195.0, lon(2.0)), StopRef("d1", "D1", 41.0 + 400 / 111_195.0, lon(0.0)))
        val line = LineDetail("x", "35", dirs = listOf(Direction("G", stops = gStops), Direction("D", stops = dStops)))
        val before = listOf(Vehicle("b1", dStops[0].lat, lon(1.5)), Vehicle("b2", 41.0, lon(1.0), dir = "G"))
        val now = listOf(Vehicle("b1", dStops[0].lat, lon(1.2)), Vehicle("b2", 41.0 + 500 / 111_195.0, lon(1.0)))
        val out = withDirections(line, now, before).associateBy { it.id }
        assertEquals("D", out["b1"]?.dir)
        assertEquals("G", out["b2"]?.dir)
    }

    @Test fun `polyline cozulur ve bozuk veri cokertmez`() {
        val p = decode(Encoded("_p~iF~ps|U_ulLnnqC_mqNvxq`@", 5))
        assertEquals(3, p.size)
        assertEquals(38.5, p[0].lat, 1e-9); assertEquals(-126.453, p[2].lon, 1e-9)
        assertEquals(1, decode(Encoded("_p~iF~ps|U_ul", 5)).size)
    }

    @Test fun `turkce arama ve sure metni`() {
        assertEquals("kadikoy iskele", fold("KADIKÖY İSKELE"))
        assertEquals("1 sa 5 dk", duration(3900)); assertEquals("1 dk", duration(10))
        assertEquals("120 m", distance(118.0)); assertEquals("1,5 km", distance(1500.0))
    }

    @Test fun `durak adlari cift ek olmadan cekimlenir`() {
        assertEquals("Kadıköy durağı", stopPlain("Kadıköy"))
        assertEquals("Kadıköy durağından", stopFrom("Kadıköy"))
        assertEquals("Kadıköy durağına", stopTo("Kadıköy"))
        assertEquals("Beşiktaş Durağı", stopPlain("Beşiktaş Durağı"))
        assertEquals("Beşiktaş Durağından", stopFrom("Beşiktaş Durağı"))
        assertEquals("Beşiktaş Durağına", stopTo("Beşiktaş Durağı"))
        assertEquals("Kadıköy İskelesi", stopPlain("Kadıköy İskelesi"))
        assertEquals("Kadıköy İskelesinden", stopFrom("Kadıköy İskelesi"))
        assertEquals("Kadıköy İskelesine", stopTo("Kadıköy İskelesi"))
        assertEquals("Taksim İstasyonu", stopPlain("Taksim İstasyonu"))
        assertEquals("Taksim İstasyonundan", stopFrom("Taksim İstasyonu"))
        assertEquals("Taksim İstasyonuna", stopTo("Taksim İstasyonu"))
        assertEquals("Esenler Otogarı", stopPlain("Esenler Otogarı"))
        assertEquals("Esenler Otogarından", stopFrom("Esenler Otogarı"))
        assertEquals("Esenler Otogarına", stopTo("Esenler Otogarı"))
        assertEquals("Sabiha Gökçen Terminali", stopPlain("Sabiha Gökçen Terminali"))
        assertEquals("Sabiha Gökçen Terminalinden", stopFrom("Sabiha Gökçen Terminali"))
        assertEquals("Sabiha Gökçen Terminaline", stopTo("Sabiha Gökçen Terminali"))
    }

    @Test fun `hoparlor varsayilan kapali ve acilip kapanabilir`() {
        assertFalse(JourneyService.speaker.value)
        JourneyService.setSpeaker(true)
        assertTrue(JourneyService.speaker.value)
        JourneyService.setSpeaker(false)
        assertFalse(JourneyService.speaker.value)
    }
}
