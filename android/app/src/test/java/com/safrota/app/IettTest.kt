package com.safrota.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant

class IettTest {
    private var t = Instant.parse("2026-12-25T05:00:00Z").toEpochMilli() // İstanbul'da 08:00
    private fun bus(id: String, at: String, lat: String = "41.0") = "{&quot;kapino&quot;:&quot;$id&quot;,&quot;boylam&quot;:&quot;29.0&quot;,&quot;enlem&quot;:&quot;$lat&quot;,&quot;hatkodu&quot;:&quot;19F&quot;,&quot;guzergahkodu&quot;:&quot;19F_G_D0&quot;,&quot;yon&quot;:&quot;KADIKÖY İSKELE&quot;,&quot;son_konum_zamani&quot;:&quot;2026-12-25 $at&quot;,&quot;yakinDurakKodu&quot;:&quot;2&quot;}"
    private fun reply(vararg b: String) = "<x><GetHatOtoKonum_jsonResult>[${b.joinToString(",")}]</GetHatOtoKonum_jsonResult></x>"
    private fun iett(post: (String) -> String) = Iett({ t }, CoroutineScope(Dispatchers.Unconfined), post)

    @Test fun `araclar okunur, eski ve sehir disi olan atilir`() = runBlocking {
        val v = iett { reply(bus("A1", "07:59:30"), bus("A2", "07:50:00"), bus("A3", "07:59:30", "0")) }.vehicles("19F")!!
        assertEquals(listOf(Vehicle("A1", 41.0, 29.0, "G", "Kadıköy İskele", 30_000, "19F_G_D0", "2")), v.vehicles)
        assertTrue(v.supported && !v.stale)
    }

    @Test fun `ayni hat art arda sorulmaz ve saatlik hak asilmaz`() = runBlocking {
        var n = 0
        val i = iett { n++; reply(bus("A1", "07:59:30")) }
        repeat(5) { i.buses(listOf("19F")) }
        assertEquals(1, n)
        repeat(300) { i.buses(listOf("H$it")) }
        assertEquals(95, n)
        t += 3_600_000
        i.buses(listOf("yeni"))
        assertEquals(96, n)
    }

    @Test fun `kendiliginden yapilan sorgu hakkin yarisini gecmez`() = runBlocking {
        var n = 0
        val i = iett { n++; reply() }
        repeat(80) { i.buses(listOf("H$it"), spare = true) }
        assertEquals(50, n)
        i.buses(listOf("19F"))
        assertEquals(51, n)
    }

    @Test fun `servis reddederse beklenir, eldeki konum bes dakika kullanilir`() = runBlocking {
        var n = 0; var down = false
        val i = iett { n++; if (down) throw IOException("500"); reply(bus("A1", "07:59:30")) }
        i.buses(listOf("19F")); down = true; t += 60_000
        assertEquals(setOf("19F"), i.buses(listOf("19F")).keys)
        i.buses(listOf("19F")); i.buses(listOf("14B"))
        assertEquals(2, n)
        t += 31_000; i.buses(listOf("14B")); assertEquals(3, n)
        t += 31_000; i.buses(listOf("14B")); assertEquals(3, n) // ikinci retten sonra bir dakika
        t += 300_000
        assertNull(i.vehicles("19F"))
    }

    @Test fun `ret sayfasi arac sanilmaz`() { assertTrue(runCatching { parseIett("<soapenv:Fault><faultstring>Policy Falsified</faultstring></soapenv:Fault>") }.isFailure); assertEquals(0, parseIett("<GetHatOtoKonum_jsonResult />").size) }
}
