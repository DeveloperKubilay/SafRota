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
        val encoded = AppJson.encodeToString(Saved.serializer(), Saved(mapLook = "satellite"))
        assertEquals("satellite", AppJson.decodeFromString<Saved>(encoded).mapLook)
    }
}
