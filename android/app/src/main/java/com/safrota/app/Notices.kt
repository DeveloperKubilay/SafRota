package com.safrota.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val METRO = "https://api.ibb.gov.tr/MetroIstanbul/api/MetroMobile/V2/GetServiceStatuses"
private fun JsonObject.text(k: String) = this[k]?.jsonPrimitive?.contentOrNull.orEmpty().replace(Regex("[\\u200b-\\u200d\\ufeff]"), "").trim()

/** İstanbul'un duyuruları, doğrudan Metro İstanbul ve İETT'den. Biri yanıt vermezse öbürü gösterilir. */
suspend fun istanbulNotices(names: List<String>): List<Notice> = coroutineScope {
    val spell by lazy { speller(names) }
    listOf(async(Dispatchers.IO) { runCatching { metroNotices(getText(METRO)) } }, async(Dispatchers.IO) { runCatching { iettNotices(askIbb("UlasimDinamikVeri/Duyurular", "GetDuyurular_json"), spell) } })
        .awaitAll().flatMap { it.getOrDefault(emptyList()) }.filter { it.text.isNotEmpty() }.distinctBy { it.line to it.text }
}

fun metroNotices(text: String): List<Notice> = (Json.parseToJsonElement(text).jsonObject["Data"] as? JsonArray).orEmpty().map { it.jsonObject }
    .filter { it.text("IsActive") == "true" }.map { Notice(it.text("LineName"), it.text("Description"), it.text("UpdateDate").take(10)) }

private val CANCELLED = Regex("^(.+?)\\s+dan\\s+saat\\s+(\\d{1,2}:\\d{2})\\s+de\\s+hareket etmesi planlanan sefer.*yap[ıi]lamayacakt.*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

/** "AVCILAR dan Saat 06:28 de hareket etmesi planlanan seferimiz ..." satırları hat başına tek duyuruda toplanır. */
fun iettNotices(xml: String, spell: (String) -> String): List<Notice> {
    val (gone, rest) = soapList(xml, "GetDuyurular_json").map { it as JsonObject }
        .map { Notice(it.text("HATKODU"), sentence(it.text("MESAJ")), Regex("\\d{2}:\\d{2}").find(it.text("GUNCELLEME_SAATI"))?.value.orEmpty()) }.partition { CANCELLED.matches(it.text) }
    return gone.groupBy { it.line }.map { (line, l) ->
        val stops = l.map { CANCELLED.matchEntire(it.text)!!.groupValues }.groupBy({ spell(titled(it[1])) }, { it[2] })
        Notice(line, "Bugün yapılmayacak seferler: " + stops.entries.joinToString("; ") { (s, t) -> "$s kalkışlı ${t.distinct().sorted().joinToString(", ")}" } + ".", l[0].`when`)
    } + rest.map { it.copy(text = spell(it.text)) }
}

private val COMMON = """yapılamayacaktır yapılamamaktadır yapılmaktadır yapılacaktır yapıp çeşitli dışına dışında durağı durağından durağında durağına durağını dönüş dönüşte dönüşlerde dönüşü gidiş gidişte
  gidişlerde gidişi kalkış kalkışlı kalkışları bitiş varış çıkarak çıkar çıkıp çıkış girecektir iki dakika yoğunluğu olduğundan olduğu istikameti istikametine istikametinde istikametinden sahil yanyol istasyon
  aşırı ışık bağlı bağlantı sağ sola karşı karşısı aşağı yukarı yağış yağışlı kış şartları şehit şehitler paşa değişiklik değiştirilmiştir güzergah güzergaha güzergahı güzergahında güzergahından
  güzergahtan güzergahtaki açık açılmıştır kapalı kapalıdır kapatılmıştır arıza arızası kaldırım yıkım yapım yapımı inşaat inşaatı başlayacaktır başlanacaktır sırasında arasında yoğun trafik nedeniyle seferlerine""".split(Regex("\\s+"))

/** Duyurularda ş, ğ, ı harfleri kayıp. Doğru yazım durak adlarından ve sık geçen sözcüklerden bulunur. */
fun speller(names: List<String>): (String) -> String {
    val seen = HashMap<String, HashMap<String, Int>>()
    for (n in names) for (w in Regex("\\p{L}{4,}").findAll(n.lowercase(TR))) seen.getOrPut(fold(w.value)) { HashMap() }.merge(w.value, 1, Int::plus)
    val right = HashMap<String, String>()
    for ((k, m) in seen) { val l = m.entries.sortedByDescending { it.value }; if (l.size == 1 || l[0].value >= l[1].value * 4) right[k] = l[0].key }
    for (w in COMMON) right[fold(w)] = w
    return { text -> Regex("\\p{L}{3,}").replace(text) { m ->
        val w = m.value; val c = right[fold(w)]
        if (fold(w) == "iski") "İSKİ" else if (c == null || w == w.uppercase(TR)) w else if (w[0].isLowerCase()) c else c.replaceFirstChar { it.titlecase(TR) }
    } }
}

private val LOANS = listOf("trafık" to "trafik", "istıkamet" to "istikamet", "ıstanbul" to "istanbul", "ıptal" to "iptal", "(t|d)akı(?!\\p{L})" to "$1aki", "(?<!\\p{L})(gırıs|giris)" to "giriş", "(?<=giriş)ı" to "i",
    "yogun" to "yoğun", "[cç]alıs" to "çalış", "degıs|degis" to "değiş", "guzerg" to "güzerg").map { (a, b) -> Regex(a) to b }
/** Servis "İ" yerine "I" gönderiyor (SEFERLERINE). Ünlü uyumuna göre i ya da ı seçilir. */
fun sentence(s: String): String {
    if (s != s.uppercase(TR)) return s
    var out = Regex("\\p{L}+").replace(s) { m ->
        val w = m.value; var front: Boolean? = null
        val next = Regex("[EİÖÜAIOU]").find(w.replace(Regex("^[^EİÖÜAOU]*I"), ""))?.value ?: "A"
        buildString { for (c in w) when (c) {
            'I' -> (front ?: (next in "EİÖÜ")).let { append(if (it) 'i' else 'ı'); front = it }
            else -> { if (c in "EİÖÜ") front = true else if (c in "AOU") front = false; append(c.toString().lowercase(TR)) }
        } }
    }
    for ((a, b) in LOANS) out = out.replace(a, b)
    return Regex("(^|[.!?]\\s*)(\\p{L})").replace(out) { it.groupValues[1] + it.groupValues[2].uppercase(TR) }
}
