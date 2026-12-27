package com.safrota.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val IZTEK = "https://openapi.izmir.bel.tr/api/iztek"

/** İzmir Büyükşehir Belediyesi'nin açık canlı otobüs servisi. */
class Izmir(private val now: () -> Long = System::currentTimeMillis, private val get: (String) -> String = { getText("$IZTEK/$it") }) {
    class Coming(val line: String, val stopsAway: Int)
    private val seen = HashMap<String, Pair<Long, String>>()

    /** Aynı soru 15 saniyede bir gider; bozuk yanıt önbelleğe alınmaz. */
    private suspend fun <T> ask(what: String, code: String, parse: (String) -> T): Pair<Long, T> = withContext(Dispatchers.IO) {
        val path = "$what/${URLEncoder.encode(code, "UTF-8")}"
        synchronized(seen) { seen[path] }?.takeIf { now() - it.first in 0 until 15_000 }?.let { (at, cached) ->
            return@withContext at to parse(cached)
        }
        val body = get(path)
        val parsed = parse(body)
        val at = now()
        synchronized(seen) { if (seen.size > 40) seen.clear(); seen[path] = at to body }
        at to parsed
    }

    suspend fun vehicles(line: String): Vehicles = ask("hatotobuskonumlari", line, ::parseIzmirVehicles).let { (at, list) -> Vehicles(true, list, now() - at) }
    suspend fun coming(stop: String): List<Coming> = ask("duragayaklasanotobusler", stop, ::parseIzmirComing).second

    companion object { val shared by lazy { Izmir() } }
}

private fun JsonObject.text(k: String) = this[k]?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.number(k: String) = text(k).replace(',', '.').toDoubleOrNull()

/** Servis alan adlarını ters kullanıyor: KoorX enlem, KoorY boylam. */
fun parseIzmirVehicles(text: String): List<Vehicle> {
    val arr = Json.parseToJsonElement(text).jsonObject["HatOtobusKonumlari"] as? JsonArray
        ?: throw java.io.IOException("İzmir servisi geçersiz yanıt verdi")
    return arr.mapNotNull {
        val o = it.jsonObject; val lat = o.number("KoorX"); val lon = o.number("KoorY")
        if (lat == null || lon == null || lat !in 37.5..39.6 || lon !in 26.0..28.7) null else Vehicle(o.text("OtobusId"), lat, lon)
    }
}
fun parseIzmirComing(text: String): List<Izmir.Coming> {
    val arr = Json.parseToJsonElement(text) as? JsonArray ?: throw java.io.IOException("İzmir servisi geçersiz yanıt verdi")
    return arr.jsonArray.mapNotNull {
        val o = it.jsonObject; val n = o.number("KalanDurakSayisi")?.toInt()
        if (n == null || n < 0 || o.text("HatNumarasi").isEmpty()) null else Izmir.Coming(o.text("HatNumarasi"), n)
    }
}

internal fun getText(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8_000; c.readTimeout = 12_000
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}
