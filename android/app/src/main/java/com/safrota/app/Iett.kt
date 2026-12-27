package com.safrota.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneId

private const val HOUR = 3_600_000L
private const val OLD = 5 * 60_000L
private val FIELDS = setOf("kapino", "boylam", "enlem", "guzergahkodu", "yon", "son_konum_zamani", "yakinDurakKodu")

/**
 * İstanbul otobüslerinin yeri, doğrudan İETT'nin açık servisinden. İstek hakkı (saatte 100) her telefonun kendisine aittir.
 */
class Iett(private val now: () -> Long = System::currentTimeMillis, private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO), private val post: (String) -> String = { askIbb("FiloDurum/SeferGerceklesme", "GetHatOtoKonum_json", "HatKodu" to it) }) {
    private class Seen(val at: Long, val buses: JsonArray)
    private val seen = HashMap<String, Seen>()
    private val going = HashMap<String, Deferred<Unit>>()
    private val sent = ArrayDeque<Long>()
    private var refusals = 0
    private var closedUntil = 0L

    /** Hak azaldıkça aynı hat daha seyrek sorulur. */
    private fun fresh() = when { sent.size < 30 -> 20_000L; sent.size < 60 -> 45_000L; else -> 120_000L }

    @Synchronized private fun start(line: String, spare: Boolean): Deferred<Unit>? {
        val t = now()
        while (sent.isNotEmpty() && t - sent.first() >= HOUR) sent.removeFirst()
        going[line]?.let { return it }
        if (t < closedUntil || sent.size >= (if (spare) 50 else 95)) return null
        if (seen[line]?.let { t - it.at < fresh() } == true) return null
        sent.addLast(t)
        return scope.async(start = CoroutineStart.LAZY) {
            val got = runCatching { parseIett(post(line)) }
            synchronized(this@Iett) {
                going.remove(line)
                got.onSuccess { seen[line] = Seen(now(), it); refusals = 0 }
                    // Servis kapalıysa üst üste sorulmaz: 30 sn, 1, 2, 4... en çok 10 dakika.
                    // Yerel bağlantı yokluğunda kota/kilit cezası uygulanmaz; aynı anda gelen hatalar tek sayılır.
                    .onFailure { err ->
                        if (err is java.net.UnknownHostException || err is java.net.NoRouteToHostException) {
                            sent.remove(t)
                        } else if (now() >= closedUntil) {
                            closedUntil = now() + minOf(600_000L, 30_000L shl minOf(refusals++, 5))
                        }
                    }
            }
            Unit
        }.also { going[line] = it; it.start() } // önce kaydedilir: yanıt anında gelirse kayıt sonsuza dek kalmasın
    }

    /** Hatların bilinen en yeni otobüsleri; yanıt vermeyen hat listede olmaz. [spare]: kullanıcının açıkça istemediği sorgu, hakkın yarısını geçmez. */
    suspend fun buses(lines: List<String>, spare: Boolean = false): Map<String, Pair<JsonArray, Long>> {
        val asks = lines.mapNotNull { start(it, spare) }
        // Geç kalan yanıt boşa gitmez, sonraki soruda hazırdır.
        withTimeoutOrNull(9_000) { asks.forEach { it.await() } }
        return synchronized(this) { lines.mapNotNull { l -> seen[l]?.takeIf { now() - it.at < OLD }?.let { l to (it.buses to it.at) } }.toMap() }
    }

    /** Hat numarası -> otobüsler. */
    suspend fun fleet(lines: List<String>, spare: Boolean = false): Map<String, List<Vehicle>> {
        val got = buses(lines, spare)
        val t = now()
        return got.mapValues { (_, b) -> b.first.mapNotNull { vehicle(it as JsonObject, t) } }
    }

    /** Haritada gösterilecek otobüsler. */
    suspend fun vehicles(line: String, spare: Boolean = false): Vehicles? {
        val (list, at) = buses(listOf(line), spare)[line] ?: return null
        val t = now()
        return Vehicles(true, list.mapNotNull { vehicle(it as JsonObject, t) }, t - at, t - at > 150_000)
    }

    companion object { val shared by lazy { Iett() } }
}

private fun JsonObject.text(k: String) = this[k]?.jsonPrimitive?.contentOrNull.orEmpty()

/** İBB'nin yanıtının içindeki liste. */
fun soapList(xml: String, method: String): JsonArray {
    val body = Regex("<${method}Result>(.*?)</${method}Result>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1) ?: if ("Result />" in xml || "Result/>" in xml) "" else throw IOException("İETT beklenmeyen yanıt verdi")
    val text = body.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    return if (text.isBlank()) JsonArray(emptyList()) else Json.parseToJsonElement(text) as? JsonArray ?: JsonArray(emptyList())
}

/** Yanıttaki araçlar, yalnız işe yarayan alanlarla. */
fun parseIett(xml: String) = JsonArray(soapList(xml, "GetHatOtoKonum_json").map { o -> JsonObject((o as JsonObject).filterKeys { it in FIELDS }) })

internal fun titled(s: String) = s.lowercase(TR).split(Regex("\\s+")).joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(TR) } }

private fun vehicle(o: JsonObject, now: Long): Vehicle? {
    val lat = o.text("enlem").toDoubleOrNull() ?: return null
    val lon = o.text("boylam").toDoubleOrNull() ?: return null
    if (lat !in 40.5..41.7 || lon !in 27.8..30.1) return null
    // Saatler İstanbul saatidir.
    val at = runCatching { LocalDateTime.parse(o.text("son_konum_zamani").replace(' ', 'T')).atZone(ZoneId.of("Europe/Istanbul")).toInstant().toEpochMilli() }.getOrNull() ?: return null
    if (now - at >= OLD) return null
    val way = o.text("guzergahkodu")
    val head = titled(o.text("yon"))
    return Vehicle(o.text("kapino"), lat, lon, if ("_G_" in way) "G" else if ("_D_" in way) "D" else null, head, maxOf(0, now - at), way, o.text("yakinDurakKodu"))
}

internal fun askIbb(service: String, method: String, vararg fields: Pair<String, String>): String {
    val c = URL("https://api.ibb.gov.tr/iett/$service.asmx").openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8_000
        c.readTimeout = 20_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=utf-8")
        c.setRequestProperty("SOAPAction", "\"http://tempuri.org/$method\"")
        val body = fields.joinToString("") { (k, v) -> "<$k>${v.replace("&", "&amp;").replace("<", "&lt;")}</$k>" }
        c.outputStream.use { it.write("""<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><$method xmlns="http://tempuri.org/">$body</$method></soap:Body></soap:Envelope>""".toByteArray()) }
        if (c.responseCode != 200) throw IOException("İETT HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}
