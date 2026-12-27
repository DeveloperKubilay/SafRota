package com.safrota.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DataUpdaterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `manifest json ayristirilir`() {
        val raw = """{"packs":{"cities":{"v":20261226,"file":"cities.zip","sha256":"abc"},"istanbul":{"v":20261227,"file":"istanbul.zip"}}}"""
        val m = AppJson.decodeFromString<DataManifest>(raw)
        assertEquals(20261226L, m.packs["cities"]?.v)
        assertEquals("cities.zip", m.packs["cities"]?.file)
        assertEquals("abc", m.packs["cities"]?.sha256)
        assertEquals(20261227L, m.packs["istanbul"]?.v)
        assertEquals("", m.packs["istanbul"]?.sha256)
    }

    @Test fun `zip atomik cikarilir ve gecici dosya kalmaz`() {
        val target = temp.newFolder("cep")
        File(target, "istanbul.cep").writeText("eski")
        val zip = temp.newFile("pack.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("istanbul.cep"))
            z.write("yeni".toByteArray())
            z.closeEntry()
            z.putNextEntry(ZipEntry("yer/205_116.z"))
            z.write("kare".toByteArray())
            z.closeEntry()
        }
        extractZipSafely(zip, target)
        assertEquals("yeni", File(target, "istanbul.cep").readText())
        assertEquals("kare", File(target, "yer/205_116.z").readText())
        assertFalse(target.walkTopDown().any { it.name.endsWith(".tmp") })
    }

    @Test(expected = IOException::class)
    fun `zip slip reddedilir`() {
        val target = temp.newFolder("cep2")
        val zip = temp.newFile("evil.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("../evil.txt"))
            z.write("bad".toByteArray())
            z.closeEntry()
        }
        extractZipSafely(zip, target)
    }

    @Test(expected = IOException::class)
    fun `bos zip reddedilir`() {
        val target = temp.newFolder("cep_empty")
        val zip = temp.newFile("empty.zip")
        ZipOutputStream(zip.outputStream()).use { }
        extractZipSafely(zip, target)
    }

    @Test fun `invalidate sonrasi api yeni veriyi okur`() {
        var ver = 1
        fun gz(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        val api = Api({ name ->
            if (name != "cities.z") null
            else ByteArrayInputStream(gz("""{"cities":[{"id":"c$ver","name":"Sehir $ver","center":[41.0,29.0]}]}"""))
        })
        kotlinx.coroutines.runBlocking {
            assertEquals("c1", api.cities().single().id)
            ver = 2
            api.invalidate()
            assertEquals("c2", api.cities().single().id)
            assertTrue(sha256Hex("abc".toByteArray()).startsWith("ba7816bf"))
        }
    }

    @Test fun `saved mapLook varsayilani auto ve serilestirilebilir`() {
        assertEquals("auto", Saved().mapLook)
        assertTrue(Saved().voice)
        assertTrue(Saved().voiceHeadphonesOnly)
        val encoded = AppJson.encodeToString(Saved.serializer(), Saved(voice = false, voiceHeadphonesOnly = false, mapLook = "satellite"))
        val decoded = AppJson.decodeFromString<Saved>(encoded)
        assertEquals("satellite", decoded.mapLook)
        assertFalse(decoded.voice)
        assertFalse(decoded.voiceHeadphonesOnly)
    }

    @Test fun `manifest maps alani ile ve alansiz ayristirilir`() {
        val raw = """{"packs":{"cities":{"v":1,"file":"cities.zip"}},"maps":{"istanbul":{"v":20261226,"url":"https://example.com/istanbul.pmtiles","bytes":95000000,"sha256":"deadbeef"}}}"""
        val m = AppJson.decodeFromString<DataManifest>(raw)
        assertEquals(20261226L, m.maps["istanbul"]?.v)
        assertEquals(95_000_000L, m.maps["istanbul"]?.bytes)
        assertEquals("deadbeef", m.maps["istanbul"]?.sha256)
        assertTrue(AppJson.decodeFromString<DataManifest>("""{"packs":{}}""").maps.isEmpty())
    }

    @Test fun `pmtiles stili yerel font ikon ve kapi numarasini korur`() {
        for (name in listOf("harita-acik.json", "harita-koyu.json")) {
            val raw = File("src/main/assets/$name").readText()
            val localStyle = buildStyleJson(raw, "/data/user/0/com.safrota.app/files/maps/istanbul.pmtiles", null, "auto")
            assertTrue(name, localStyle.contains("pmtiles://file:///data/user/0/com.safrota.app/files/maps/istanbul.pmtiles"))
            assertTrue(name, localStyle.contains("\"sprite\":\"asset://sprites/ofm\""))
            assertTrue(name, localStyle.contains("\"glyphs\":\"asset://glyphs/{fontstack}/{range}.pbf\""))
            assertTrue(name, localStyle.contains("\"id\":\"housenumber\""))

            val satStyle = buildStyleJson(raw, "/data/user/0/com.safrota.app/files/maps/istanbul.pmtiles", null, "satellite")
            assertTrue(name, satStyle.contains("World_Imagery"))
            assertTrue(name, satStyle.contains("\"id\":\"housenumber\""))
        }
    }

    @Test fun `cevrimdisi sprite ve turkce font dosyalari mevcut`() {
        val assets = File("src/main/assets")
        for (s in listOf("ofm.json", "ofm.png", "ofm@2x.json", "ofm@2x.png")) {
            val f = File(assets, "sprites/$s")
            assertTrue(f.path, f.isFile && f.length() > 0)
        }
        val fonts = listOf("NotoSans-Regular", "NotoSans-Bold", "NotoSans-Italic")
        val ranges = listOf("0-255", "256-511", "512-767", "768-1023", "1024-1279", "1536-1791", "7680-7935", "8192-8447", "8448-8703")
        for (font in fonts) for (rng in ranges) {
            val f = File(assets, "glyphs/$font/$rng.pbf")
            assertTrue(f.path, f.isFile && f.length() > 0)
        }
    }

    @Test fun `81 il resmi sinirlari ve il eslemesi gecerli`() {
        val raw = File("src/main/assets/iller.json").readText()
        val list = AppJson.decodeFromString<List<Province>>(raw)
        assertEquals(81, list.size)
        assertEquals((1..81).toList(), list.map { it.plate }.sorted())
        assertEquals(81, list.map { it.id }.toSet().size)
        for (p in list) {
            assertEquals(p.id, 4, p.bounds.size)
            assertTrue(p.id, p.bounds[0] < p.bounds[2] && p.bounds[1] < p.bounds[3])
        }
        assertEquals("karabuk", provinceOf("safranbolu"))
        assertEquals("zonguldak", provinceOf("eregli"))
        assertEquals(null, provinceOf("tcdd"))
        assertEquals("istanbul", provinceOf("istanbul"))
    }

    @Test(expected = IOException::class)
    fun `openWithRedirects http adresini reddeder`() {
        openWithRedirects("http://example.com/map.pmtiles", 1_000, 1_000)
    }

    @Test fun `extractZipSafely 5000 ustu dosyayi kabul eder`() {
        val target = temp.newFolder("cep_many")
        val zip = temp.newFile("many.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for (i in 0 until 5_005) {
                z.putNextEntry(ZipEntry("yol/$i.z"))
                z.write(byteArrayOf(1))
                z.closeEntry()
            }
        }
        extractZipSafely(zip, target)
        assertEquals(5_005, File(target, "yol").listFiles()?.size)
    }
}
