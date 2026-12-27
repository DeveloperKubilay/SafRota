package com.safrota.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Uygulamanın içindeki gerçek veriyle, hiç ağ olmadan. */
class ApiTest {
    private val open = { n: String -> File("src/main/assets/cep/$n").takeIf { it.exists() }?.inputStream() }
    private val none = Iett(post = { throw java.io.IOException("ağ yok") })
    private var clock = Cep(open("istanbul.cep")!!).let { (it.firstDay + 5) * 86_400_000L + 6 * 3_600_000L } // 09:00
    private fun api(izmir: Izmir = Izmir(get = { throw java.io.IOException("ağ yok") })) = Api(open, none, izmir, geocode = { _, _, _, _ -> emptyList() }) { clock }
    private val kuyubasi = LatLon(40.9861, 29.0480)

    @Test fun `her sehir acilir, hatlari ve panolari calisir`() = runBlocking {
        val api = api()
        for (c in api.cities()) {
            val stops = api.stops(c.id).second; val lines = api.lines(c.id); api.network(c.id)
            assertTrue(c.id, stops.isNotEmpty() && lines.isNotEmpty())
            for (l in lines) assertEquals(l.id, api.line(l.id).id)
            val l = lines.maxBy { it.today }
            assertTrue(c.id, api.times(l.id, 0).times.isNotEmpty() || l.noSchedule)
            assertTrue(c.id, api.stop(stops[stops.size / 2].id).name.isNotEmpty())
        }
    }

    @Test fun `saatler dosyanin sonundan bir yil sonra da var`() = runBlocking {
        clock += 371 * 86_400_000L
        assertTrue(api().plan("istanbul", Place("", 40.9861, 29.0480), Place("", 41.0370, 28.9850), null, false).routes.isNotEmpty())
    }

    @Test fun `yururken sokaktan gidilir`() = runBlocking {
        val s = Streets(open)
        val (m, line) = s.walk(kuyubasi, LatLon(40.9905, 29.0290), 4000.0)!! // Söğütlüçeşme
        assertTrue("$m", m in 1650.0..2600.0 && line.size > 10)
        assertEquals(m, line.zipWithNext { a, b -> meters(a.lat, a.lon, b.lat, b.lon) }.sum(), m * 0.03)
        assertTrue(s.walk(LatLon(41.0330, 28.9385), LatLon(41.0395, 28.9490), 3240.0).let { it == null || it.first > 1800 }) // Haliç'in karşısı
    }

    @Test fun `yer aramasi`() = runBlocking {
        val api = api(); suspend fun first(q: String) = api.search("istanbul", q, kuyubasi)
        for ((q, want) in listOf("ikea" to "ikea", "taksim meydani" to "taksim", "topkapı üniversitesi altunizade" to "altunizade", "capitol" to "capitol", "bagdat caddesi" to "bagdat", "kadikoy" to "kadikoy", "galatasary lisesi" to "galatasaray"))
            assertTrue(q, first(q).take(3).any { want in fold(it.name) })
        assertTrue(first("eczane").let { l -> l.size == 15 && meters(kuyubasi.lat, kuyubasi.lon, l[0].lat, l[0].lon) < 500 })
        assertTrue(first("qwxzqwxz").isEmpty())
        assertTrue(first("bagdat caddesi no 90").any { "bagdat" in fold(it.name) })
        assertTrue(first("kadikoy mahj no 12").any { "kadikoy" in fold(it.name) })
        assertTrue(api.shops(4098, 2904).size > 20); assertTrue(api.name("istanbul", 40.9861, 29.0480)!!.isNotEmpty())
    }

    @Test fun `photon adres ayristirma`() {
        val json = """
            {"type":"FeatureCollection","features":[
              {"type":"Feature","properties":{"countrycode":"TR","street":"Bağdat Caddesi","housenumber":"90","locality":"Fenerbahçe Mahallesi","city":"İstanbul"},"geometry":{"type":"Point","coordinates":[29.0420,40.9802]}},
              {"type":"Feature","properties":{"countrycode":"DE","street":"Berliner Str","housenumber":"90","city":"Berlin"},"geometry":{"type":"Point","coordinates":[13.4050,52.5200]}},
              {"type":"Feature","properties":{"countrycode":"TR","street":"Kızılay","housenumber":"1","city":"Ankara"},"geometry":{"type":"Point","coordinates":[32.8541,39.9208]}}
            ]}
        """.trimIndent()
        val parsed = parsePhoton(json, kuyubasi, listOf(40.837, 28.186, 41.314, 29.595))
        assertEquals(1, parsed.size)
        assertEquals("Bağdat Caddesi No:90", parsed[0].name)
        assertEquals("Fenerbahçe Mahallesi, İstanbul", parsed[0].area)
    }

    @Test fun `sistem geocoder adres bicimlendirme`() {
        val p1 = formatGeocodedAddress("Bağdat Cd.", "90", "90", "Fenerbahçe", "Kadıköy", "İstanbul", null, 40.98, 29.04)!!
        assertEquals("Bağdat Cd. No:90", p1.name)
        assertEquals("Fenerbahçe, Kadıköy, İstanbul", p1.area)
        val p2 = formatGeocodedAddress("Atatürk Cd.", "12", "Örnek Plaza", "Merkez", "Kadıköy", "İstanbul", null, 40.99, 29.03)!!
        assertEquals("Örnek Plaza (Atatürk Cd. No:12)", p2.name)
        val p3 = formatGeocodedAddress("Bağdat Cd.", "No:149", "No:149", "Fenerbahçe", "Kadıköy", "İstanbul", null, 40.98, 29.04)!!
        assertEquals("Bağdat Cd. No:149", p3.name)
        val p4 = formatGeocodedAddress("Bağdat Caddesi", "42", "b", "Fenerbahçe", "Kadıköy", "İstanbul", null, 40.98, 29.04)!!
        assertEquals("Bağdat Caddesi No:42", p4.name)
    }

    @Test fun `adres tespiti ve sonuc birlestirme`() {
        assertTrue(looksLikeAddress("Bağdat Caddesi No 90"))
        assertTrue(looksLikeAddress("No 12"))
        assertTrue(!looksLikeAddress("Kadıköy"))
        assertTrue(!looksLikeAddress("19F"))
        val online = listOf(Place("Bağdat Caddesi No:90", 40.9802, 29.0420, "place", "Fenerbahçe, İstanbul"))
        val local = listOf(
            Place("Bağdat Caddesi No:90", 40.9803, 29.0421, "place", "Kadıköy"),
            Place("Bağdat Caddesi", 40.9750, 29.0500, "street", "Kadıköy"),
        )
        val merged = mergePlaces(online, local)
        assertEquals(2, merged.size)
        assertEquals("Fenerbahçe, İstanbul", merged[0].area)
        assertEquals("Bağdat Caddesi", merged[1].name)

        assertTrue(shouldSearchOnline("Moda Kahve"))
        assertTrue(shouldSearchOnline("Bağdat Caddesi"))
        assertTrue(shouldSearchOnline("Bağdat Caddesi No:42/B"))
        assertTrue(!shouldSearchOnline("19F"))
        assertTrue(!shouldSearchOnline("M4"))
        assertTrue(!shouldSearchOnline("Eczane"))
        assertTrue(!shouldSearchOnline("ab"))

        assertEquals("Bağdat Caddesi No:42/B", normalizeTurkishAddress("Bağdat Cd. No:42/B"))
        assertEquals("Moda Sokağı Kadıköy Mahallesi", normalizeTurkishAddress("Moda Sk. Kadıköy Mah."))

        val shopRemote = listOf(Place("Yıldız Börek", 40.9900, 29.0500, "place", "Kadıköy, İstanbul"))
        val shopLocal = listOf(Place("Yıldız Parkı", 40.9862, 29.0481, "place", "Kadıköy"))
        val rankedShop = mergeSearchResults("Yıldız Börek", shopRemote, shopLocal, kuyubasi)
        assertEquals("Yıldız Börek", rankedShop[0].name)

        val addrRemote = listOf(Place("Bağdat Caddesi No:42/B", 40.9810, 29.0424, "place", "Feneryolu, İstanbul"))
        val addrLocal = listOf(Place("Bağdat Caddesi", 40.9800, 29.0420, "street", "Kadıköy"))
        val rankedAddr = mergeSearchResults("Bağdat Caddesi No:42/B", addrRemote, addrLocal, kuyubasi)
        assertEquals("Bağdat Caddesi No:42/B", rankedAddr[0].name)

        assertEquals("42", extractHouseNumber("fenerbahce mah no 42 bagd"))
        assertEquals("42/B", extractHouseNumber("Bağdat Cd. No:42/B"))
        assertEquals("12", extractHouseNumber("no 12 atatu"))
        assertEquals(null, extractHouseNumber("Kadıköy"))

        val expanded = expandAddressQueries(
            "fenerbahce mah no 42 bagd",
            listOf(
                Place("Bağdat Parkı", 40.9800, 29.0420, "place", "Fenerbahçe Mahallesi, Kadıköy"),
                Place("Bağdat Caddesi", 40.9800, 29.0420, "street", "Fenerbahçe Mahallesi, Kadıköy"),
            ),
        )
        assertEquals(listOf("Bağdat Caddesi No:42, Fenerbahçe Mahallesi, Kadıköy"), expanded)

        val jumbledRemote = listOf(
            Place("Fenerbahçe", 40.9780, 29.0400, "place", "Kadıköy, İstanbul"),
            Place("Bağdat Caddesi No:42", 40.9810, 29.0424, "place", "Fenerbahçe, Kadıköy, İstanbul"),
        )
        val jumbledLocal = listOf(Place("Bağdat Caddesi", 40.9800, 29.0420, "street", "Fenerbahçe Mahallesi, Kadıköy"))
        val rankedJumbled = mergeSearchResults("fenerbahce mah no 42 bagd", jumbledRemote, jumbledLocal, kuyubasi)
        assertEquals("Bağdat Caddesi No:42", rankedJumbled[0].name)
        assertEquals("Bağdat Caddesi", rankedJumbled[1].name)
        assertEquals("Fenerbahçe", rankedJumbled[2].name)

        runBlocking {
            val foundLocal = api().searchLocal("istanbul", "zuhtupasa mah no 42 bagd", kuyubasi)
            assertTrue(foundLocal.any { "bagdat" in fold(it.name) && it.kind == "street" })
            val messyLocal = api().searchLocal("istanbul", "kat 3 daire 5 no42 zuhtupasa mah bagd", kuyubasi)
            assertTrue(messyLocal.any { "bagdat" in fold(it.name) && it.kind == "street" })
        }

        assertEquals("42", extractHouseNumber("kat 3 daire 5 bağdat cd 42"))
        assertEquals("42", extractHouseNumber("no42 bağdat"))
        assertEquals("42/b", extractHouseNumber("kat 2 d:5 no:42/b bağdat cd"))
        assertEquals("Bağdat Caddesi No:42", normalizeTurkishAddress("Kat 3 Daire 5 Bağdat Cd. No:42"))
        assertEquals("Mahir İz Caddesi", normalizeTurkishAddress("Mahir İz Caddesi"))
        assertEquals("Caferağa Mahallesi", normalizeTurkishAddress("Caferağa Mh."))
        assertEquals("D100 Yanyol", normalizeTurkishAddress("D100 Yanyol"))
        assertEquals("Bağdat Caddesi No:42", normalizeTurkishAddress("2. Kat A Blok Bağdat Cd. No:42"))
        assertEquals(null, extractHouseNumber("4. Levent"))
        assertTrue(!looksLikeAddress("4. Levent"))
        assertEquals(null, extractHouseNumber("15 Temmuz"))
        assertTrue(!looksLikeAddress("15 Temmuz"))
        assertEquals("25", extractHouseNumber("19 Mayıs Caddesi 25"))
        assertEquals("12", extractHouseNumber("2045. Sokak 12"))
        assertEquals("12", extractHouseNumber("2045. Sk. 12"))
        assertEquals(null, extractHouseNumber("15. Sk."))
        assertEquals("2045", extractHouseNumber("2045. Skoda"))
        assertEquals("12", extractHouseNumber("2045. Skoda 12"))
        assertTrue(withinSearchArea(41.0766, 28.2464, LatLon(40.9861, 29.0480), listOf(40.837, 28.186, 41.314, 29.595)))
        assertTrue(withinSearchArea(39.9208, 32.8541, LatLon(40.9861, 29.0480), null))
        assertTrue(!withinSearchArea(52.5200, 13.4050, LatLon(40.9861, 29.0480), null))
        val reordered = expandAddressQueries("no 15 tunalı hilmi cad", emptyList())
        assertEquals(1, reordered.size)
        assertTrue(reordered[0].equals("tunalı hilmi Caddesi No:15", ignoreCase = true))
        val sameNumStreet = expandAddressQueries("15. Sokak 15", emptyList())
        assertEquals(listOf("15. Sokak No:15"), sameNumStreet)
        val dupPrimary = mergePlaces(
            listOf(
                Place("Bağdat Caddesi No:42", 40.9810, 29.0424, "place", "Kadıköy"),
                Place("Bağdat Caddesi No:42", 40.9811, 29.0425, "place", "Kadıköy"),
            ),
            emptyList(),
        )
        assertEquals(1, dupPrimary.size)
        runBlocking {
            val levent = api().searchLocal("istanbul", "4. levent", kuyubasi)
            assertTrue(levent.any { "4. levent" in it.name.lowercase(TR) })
            val unknownPharmacy = api().searchLocal("istanbul", "qwxz eczanesi", kuyubasi)
            assertTrue(unknownPharmacy.isEmpty())
            val unknownDutyPharmacy = api().searchLocal("istanbul", "nobetci qwxz eczanesi", kuyubasi)
            assertTrue(unknownDutyPharmacy.isEmpty())
        }
    }

    @Test fun `izmir canli`() = runBlocking {
        assertEquals(38.39848167, parseIzmirVehicles("""{"HatOtobusKonumlari":[{"KoorX":"38,39848167","KoorY":"27,13384167","OtobusId":10014}],"HataVarMi":false}""")[0].lat, 1e-6)
        val cep = Cep(open("izmir.cep")!!)
        val p = cep.patterns.first { cep.lines[it.line].mode == "bus" && it.stops.size > 12 }; val l = cep.lines[p.line]
        val live = api(Izmir(get = { """[{"KalanDurakSayisi":3,"HattinYonu":1,"HatNumarasi":${l.short},"HatAdi":"A - B","OtobusId":1}]""" }))
        val b = live.board(cep.ids[p.stops[8]])
        assertTrue(b.live == "ok" && b.rows.any { it.source == "live" && it.stopsAway == 3 && it.line == l.short })
        assertEquals("failed", api().board(cep.ids[p.stops[8]]).live)
    }

    @Test(expected = java.io.IOException::class)
    fun `izmir dizi disi json yanitini hata olarak firlatir`() {
        parseIzmirComing("""{"HataVarMi":true,"Mesaj":"Servis kapali"}""")
    }

    @Test(expected = java.io.IOException::class)
    fun `izmir arac listesi eksikse hata firlatir`() {
        parseIzmirVehicles("""{"HataVarMi":true,"Mesaj":"Servis kapali"}""")
    }

    @Test fun `iett cevrimdisi hatada kilitlenmez`() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val offline = java.util.concurrent.atomic.AtomicBoolean(true)
        val iett = Iett(now = { 1_000_000L }, post = {
            calls.incrementAndGet()
            if (offline.get()) throw java.net.UnknownHostException("offline")
            """<GetHatOtoKonum_jsonResult>[]</GetHatOtoKonum_jsonResult>"""
        })
        assertTrue(iett.buses(listOf("19F", "16F", "14M", "15F")).isEmpty())
        assertEquals(4, calls.get())
        offline.set(false)
        val after = iett.buses(listOf("19F"))
        assertEquals(5, calls.get())
        assertTrue(after.containsKey("19F"))
    }

    @Test fun `istanbul son durakta gelen otobus kalkis olarak gosterilmez`() {
        val cep = Cep(open("istanbul.cep")!!)
        val p = cep.patterns.firstOrNull { pat ->
            val l = cep.lines[pat.line]
            l.mode == "bus" && pat.code.isNotEmpty() && pat.stops.size >= 4 &&
                cep.codes[pat.stops[pat.stops.size - 2]].isNotEmpty() &&
                cep.calls[pat.stops.last()].toList().chunked(2).all { cep.patterns[it[0]].let { other -> other.line != pat.line || other.code != pat.code || it[1] == other.stops.lastIndex } }
        } ?: return
        val line = cep.lines[p.line]
        val endStopId = cep.ids[p.stops.last()]
        val prevCode = cep.codes[p.stops[p.stops.size - 2]]
        val local = Local(cep) { clock }
        val board = local.board(endStopId, buses = mapOf(line.short to listOf(Vehicle("v1", cep.lat[p.stops.last()], cep.lon[p.stops.last()], way = p.code, near = prevCode, ageMs = 5_000L))))!!
        assertTrue(board.rows.none { it.source == "live" && it.lineId == line.id })
    }

    @Test fun `yurumekten mantiksiz kisa otobus secenegi elenir`() = runBlocking {
        // Kuyubaşı -> Söğütlüçeşme: ~1.8 km yürüyüş; sunulan herhangi bir toplu taşıma rotası yürüyüşten anlamlı avantaj sağlamalı.
        val sogutlucesme = LatLon(40.9905, 29.0290)
        val p = api().plan("istanbul", Place("", kuyubasi.lat, kuyubasi.lon), Place("", sogutlucesme.lat, sogutlucesme.lon), null, false)
        val foot = p.walk
        if (foot != null) {
            for (r in p.routes) {
                assertTrue("Mantıksız rota: walk=${r.walkMeters}/${foot.walkMeters}, sec=${r.seconds}/${foot.seconds}",
                    !(r.walkMeters >= foot.walkMeters * 0.85 && r.seconds >= foot.seconds))
            }
        }
        // Ayrıca her otobüs adımının şekli en az 2 noktadan oluşmalı.
        for (r in p.routes) {
            for (l in r.legs.filter { it.isRide }) {
                assertTrue(l.line, decode(l.shape).size >= 2)
            }
        }
    }

    @Test fun `duyurular`() {
        assertEquals("Güzergahtaki yoğun trafik nedeniyle seferlerine", sentence("GÜZERGAHTAKI YOGUN TRAFIK NEDENIYLE SEFERLERINE"))
        val row = { t: String -> """{"HATKODU":"30M","MESAJ":"$t","GUNCELLEME_SAATI":"Kayit Saati: 06:10"}""" }
        val list = iettNotices("<GetDuyurular_jsonResult>[${row("BESIKTAS PERONLAR dan Saat 07:33 de hareket etmesi planlanan seferimiz  çesitli nedenlerle yapilamayacaktir.")},${row("BESIKTAS PERONLAR dan Saat 06:35 de hareket etmesi planlanan seferimiz  çesitli nedenlerle yapilamayacaktir.")},${row("Bagdat caddesi kapalıdır, güzergah dısına çıkar")}]</GetDuyurular_jsonResult>", speller(listOf("Beşiktaş Peronlar", "Bağdat Caddesi")))
        assertEquals(listOf("Bugün yapılmayacak seferler: Beşiktaş Peronlar kalkışlı 06:35, 07:33.", "Bağdat caddesi kapalıdır, güzergah dışına çıkar"), list.map { it.text })
        assertEquals("T3", metroNotices("""{"Data":[{"Description":"Kapalı.","IsActive":true,"LineName":"T3","UpdateDate":"2026-10-19T07:44"},{"IsActive":false,"LineName":"M1"}]}""").single().line)
    }
}
