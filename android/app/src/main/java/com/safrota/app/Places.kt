package com.safrota.app

import java.io.InputStream
import java.lang.ref.SoftReference
import java.nio.charset.Charset
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.min

private val LATIN: Charset = Charset.forName("windows-1254")
/** windows-1254 baytı -> sade harf; 0 = sözcük arası, 1 = yok say (kesme işareti). */
private val PLAIN = ByteArray(256) { i -> fold(String(byteArrayOf(i.toByte()), LATIN)).let { s -> when { s.isEmpty() -> 0; s[0] in "'’`´" -> 1; s[0].isLetterOrDigit() -> strip(s[0]).code.toByte(); else -> 0 } } }
private fun strip(c: Char) = if (c.code < 128) c else java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD)[0].takeIf { it.code < 128 } ?: '\u0002'

private val MAJOR = Regex("^(city|town|suburb|quarter|neighbou?rhood|aerodrome|hospital|university|marketplace|mall|department_store|stadium|museum|attraction|bus_station|castle|square)")
private val STEM = Regex("^(universite|kampus|yerleske|hastane|magaza|sube|eczane|okul|lise|cami|muze|market|merkez)(si|su|i|u|leri|lari)$")
/** Tür adı yazılınca adında geçen değil, en yakındakiler gelir. */
private val KINDS = setOf("eczane", "market", "supermarket", "bakkal", "atm", "bankamatik", "banka", "pastane", "firin", "kafe", "lokanta", "restoran", "yemek", "hastane", "klinik", "poliklinik", "tuvalet", "wc", "benzinlik", "kuafor", "berber", "otopark", "kirtasiye", "nalbur", "cami", "kargo", "veteriner", "kutuphane")
private val SAME = mapOf("cafe" to "kafe", "kahve" to "kafe", "ekmek" to "firin", "tatlici" to "pastane", "restaurant" to "restoran", "yerleske" to "kampus")
private val ALIAS = listOf(Regex("^(buyuk istanbul|istanbul|esenler|bayrampasa) otogari?$") to "15 temmuz demokrasi otogari", Regex("^(istanbul |sisli )?cevahir( avm)?$") to "cevahir", Regex("^harem otogari?$") to "harem")
private val ADDRESS_NOISE = setOf(
    "no", "numara", "kat", "daire", "apt", "apartmani", "blok",
    "ic", "dis", "kapi", "bina", "d", "k", "sitesi", "site",
    "mah", "mh", "mahj", "mahl", "mahalle", "mahallesi", "sok", "sk", "sokak", "sokagi",
    "cad", "cd", "cadde", "caddesi", "bulvar", "blv", "bulvari",
)
private val HOUSE_NUM = Regex("^\\d+[a-z]?$")
private val COMPOUND_NOISE = Regex("^(?:no|kat|daire|blok|k|d)\\d+[a-z]?$")
private fun isAddressNoise(w: String) = w in ADDRESS_NOISE || HOUSE_NUM.matches(w) || COMPOUND_NOISE.matches(w)
/** Haritada gösterilmeyen türler. */
private val HIDDEN = setOf("street", "neighbourhood", "building", "residential", "suburb", "quarter", "village", "town", "city", "hamlet", "locality", "islet", "island", "square", "water", "wood", "bay", "beach", "forest", "industrial", "commercial", "retail", "construction", "apartments", "house", "")

/** Dükkânlar, kurumlar, mahalleler ve sokaklar. Adlar bellekte bayt olarak durur, baştan sona taranır. */
class Places(private val open: (String) -> InputStream?) {
    private class Tile(b: Bytes, y: Int, x: Int) {
        val size = b.n()
        val areas = Array(b.n()) { b.s() }
        val types = Array(b.n()) { b.s() to b.s().split(' ') }
        val names: ByteArray; val at = IntArray(size + 1)
        init { val l = b.n(); names = b.bytes(l); var k = 1; for (i in 0 until l) if (names[i] == '\n'.code.toByte()) at[k++] = i + 1; at[size] = l + 1 }
        val area = IntArray(size) { b.n() }
        val type = IntArray(size) { b.n() }
        val sure = ByteArray(size) { b.n().toByte() }
        val lat: IntArray; val lon: IntArray
        init { var e = y * 20_000; lat = IntArray(size) { e += b.z(); e }; e = x * 25_000; lon = IntArray(size) { e += b.z(); e } }
        val plain = areas.map { words(it) }
        fun name(i: Int) = String(names, at[i], at[i + 1] - at[i] - 1, LATIN)
        fun place(i: Int) = Place(name(i), lat[i] / 1e5, lon[i] / 1e5, kind = if (types[type[i]].first == "street") "street" else "place", area = areas[area[i]])
    }

    private val tiles = HashMap<String, SoftReference<Tile>>()
    private val none = HashSet<String>()
    fun clear() = synchronized(tiles) { tiles.clear(); none.clear() }
    private fun tile(y: Int, x: Int): Tile? = synchronized(tiles) {
        val k = "${y}_$x"
        if (k in none) null else tiles[k]?.get() ?: open("yer/$k.z").let { f -> if (f == null) { none.add(k); null } else Tile(Bytes(f, "SY1"), y, x).also { tiles[k] = SoftReference(it) } }
    }
    private fun around(at: LatLon, ring: Int): List<Tile> {
        val y = floor(at.lat * 5).toInt(); val x = floor(at.lon * 4).toInt()
        return (-ring..ring).flatMap { i -> (-ring..ring).mapNotNull { j -> tile(y + i, x + j) } }
    }

    private class Hit(val score: Double, val place: Place, val key: String)

    fun search(typed: String, here: LatLon, stops: List<Place> = emptyList()): List<Place> {
        val text = fold(typed.trim()).let { t -> ALIAS.firstOrNull { it.first.matches(t) }?.second ?: t }
        val rawWords = words(text).map { w -> STEM.replace(w, "$1").let { SAME[it] ?: it } }
        val allWords = rawWords.filter { it.length > 1 || it[0].isDigit() || rawWords.size == 1 }.take(12)
        if (allWords.isEmpty() || (allWords[0].length < 2 && !allWords[0][0].isDigit())) return emptyList()
        val words = allWords.take(6)
        val first = searchWords(words, here, stops)
        if (first.isNotEmpty()) return first
        val cleaned = allWords.filterNot(::isAddressNoise).take(6)
        if (cleaned.isNotEmpty() && cleaned != words && cleaned.any { it.length >= 2 }) {
            val second = searchWords(cleaned, here, stops)
            if (second.isNotEmpty()) return second
        }
        val pool = if (cleaned.isNotEmpty()) cleaned else words
        if (pool.size >= 2) {
            for (drop in pool.indices.sortedBy { pool[it].length }) {
                val subset = pool.filterIndexed { i, _ -> i != drop }
                val core = subset.filter { it !in setOf("en", "yakin", "nobetci") }
                if (core.size == 1 && core[0].removeSuffix("ler").removeSuffix("lar") in KINDS) continue
                if (subset.any { it.length >= 2 }) {
                    val found = searchWords(subset, here, stops)
                    if (found.isNotEmpty()) return found
                }
            }
        }
        return emptyList()
    }

    private fun searchWords(words: List<String>, here: LatLon, stops: List<Place>): List<Place> {
        words.filter { it !in setOf("en", "yakin", "nobetci") }.singleOrNull()?.removeSuffix("ler")?.removeSuffix("lar")?.takeIf { it in KINDS }?.let { kind ->
            var fallback = emptyList<Place>()
            for (ring in 1..2) {
                val near = around(here, ring).flatMap { t -> val ok = t.types.map { kind in it.second }; (0 until t.size).filter { ok[t.type[it]] && (t.sure[it] == 0.toByte() || t.sure[it] >= 70) }.map { t to it } }
                    .map { (t, i) -> meters(here.lat, here.lon, t.lat[i] / 1e5, t.lon[i] / 1e5) to (t to i) }.sortedBy { it.first }.take(15).map { (_, p) -> p.first.place(p.second) }
                if (near.size >= 5) return near
                if (near.isNotEmpty()) fallback = near
            }
            if (fallback.isNotEmpty()) return fallback
        }
        for (loose in listOf(false, true)) {
            val hits = ArrayList<Hit>()
            fun score(name: Int, missing: Int, exact: Boolean, major: Boolean, sure: Int, lat: Double, lon: Double): Double {
                val km = meters(here.lat, here.lon, lat, lon) / 1000
                return 8.0 * missing / words.size + min(3.0, 0.5 * maxOf(0, name - words.size)) - (if (exact) 5 else 0) - (if (major) 3 else 0) + (if (sure > 0) 0.5 + 4 * (1 - sure / 100.0) else 0.0) + min(9.0, 1.3 * log2(1 + km / 2)) + if (km > 100) 5 else 0
            }
            for (t in around(here, 4)) {
                val byArea = t.plain.map { a -> bits(words) { w -> a.any { it.startsWith(w) } } }
                val byType = t.types.map { a -> bits(words) { w -> a.second.any { it.startsWith(w) } } }
                val full = (1 shl words.size) - 1
                for (i in 0 until t.size) {
                    val rest = byArea[t.area[i]] or byType[t.type[i]]
                    val got = scan(t.names, t.at[i], t.at[i + 1] - 1, loose, words)
                    val mine = got and 0xff
                    // Yalnız mahallesi tutan yer sonuç değildir.
                    if (mine or rest != full || mine == 0 && byType[t.type[i]] == 0) continue
                    val count = got shr 8; val type = t.types[t.type[i]].first
                    val place = t.place(i); val key = words(place.name).joinToString(" ")
                    val s = score(count, Integer.bitCount(full and mine.inv()), key == words.joinToString(" "), MAJOR.containsMatchIn(type) && (t.sure[i] == 0.toByte() || type.startsWith("neigh")) || known(type, key), t.sure[i].toInt(), place.lat, place.lon)
                    // "koç" yazana "Kocaeli" değil, önce "Koç" gelir.
                    val part = key.split(' ').let { all -> words.count { w -> all.none { STEM.replace(it, "$1") == w } } }
                    hits.add(Hit(s + part * 0.8 + (if (type == "street") 1.0 else 0.0), place, key))
                }
            }
            for (p in stops) {
                val name = words(p.name)
                if (words.all { w -> name.any { it.startsWith(w) } }) hits.add(Hit(score(name.size, 0, name == words, p.mode != "bus", 0, p.lat, p.lon) + if (p.mode == "bus") 2.0 else 0.0, p, name.joinToString(" ")))
            }
            val kept = ArrayList<Hit>()
            for (h in hits.sortedBy { it.score }) {
                if (kept.none { it.key == h.key && (it.place.kind == "stop" && h.place.kind == "stop" && meters(it.place.lat, it.place.lon, h.place.lat, h.place.lon) < 1500 || it.place.kind == h.place.kind && (it.place.area == h.place.area || meters(it.place.lat, it.place.lon, h.place.lat, h.place.lon) < 400)) }) kept.add(h)
                if (kept.size == 15) break
            }
            if (kept.isNotEmpty() || words.all { it.length < 5 }) return kept.map { it.place }
        }
        return emptyList()
    }

    /** Haritaya yaklaşınca görünen yerler; [y] ve [x] derecenin yüzde biri. */
    fun square(y: Int, x: Int): List<Place> {
        val t = tile(floor(y / 20.0).toInt(), floor(x / 25.0).toInt()) ?: return emptyList()
        val sorted = (0 until t.size).filter { t.lat[it] / 1000 == y && t.lon[it] / 1000 == x && (t.sure[it] == 0.toByte() || t.sure[it] >= 85) && t.types[t.type[it]].first !in HIDDEN }
            .sortedByDescending {
                val type = t.types[t.type[it]].first
                val boost = if (type == "university" || MAJOR.containsMatchIn(type)) 1000 else 0
                boost + (if (t.sure[it] == 0.toByte()) 100 else t.sure[it].toInt())
            }.map { t.place(it) }
        val kept = ArrayList<Place>(200)
        for (p in sorted) {
            val k = fold(p.name)
            if (kept.none { fold(it.name) == k && meters(it.lat, it.lon, p.lat, p.lon) < 150.0 }) {
                kept.add(p)
                if (kept.size == 200) break
            }
        }
        return kept
    }

    /** Basılan noktanın adı: dibindeki yer, yoksa yakındaki sokak. */
    fun name(lat: Double, lon: Double): String? {
        val t = tile(floor(lat * 5).toInt(), floor(lon * 4).toInt()) ?: return null
        val y = (lat * 1e5).toInt(); val x = (lon * 1e5).toInt()
        val near = (0 until t.size).filter { Math.abs(t.lat[it] - y) < 250 && Math.abs(t.lon[it] - x) < 330 }.map { it to meters(lat, lon, t.lat[it] / 1e5, t.lon[it] / 1e5) }.sortedBy { it.second }
        val pick = near.firstOrNull { it.second < 25 && t.types[t.type[it.first]].first !in HIDDEN } ?: near.firstOrNull { t.types[t.type[it.first]].first == "street" } ?: near.firstOrNull() ?: return null
        return t.name(pick.first) + if (pick.second < 25) "" else " yakını"
    }

    private companion object {
        fun words(s: String) = fold(s).replace(Regex("['’`´]"), "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        fun known(type: String, key: String) = type == "shopping_mall" && Regex("\\bavm\\b|alisveris|outlet|\\bmall\\b").containsMatchIn(key) || type == "college_university" && Regex("universite|university|kampus|yerleske").containsMatchIn(key)
        inline fun bits(words: List<String>, ok: (String) -> Boolean): Int { var r = 0; words.forEachIndexed { k, w -> if (ok(w)) r = r or (1 shl k) }; return r }

        /** Adda geçen sözcüklerin bitleri, 8. bitten sonra sözcük sayısı. */
        fun scan(b: ByteArray, from: Int, to: Int, loose: Boolean, words: List<String>): Int {
            var r = 0; var count = 0; var inside = false; var i = from
            while (i < to) {
                val c = PLAIN[b[i].toInt() and 255].toInt()
                if (c == 0) inside = false
                else if (c != 1 && !inside) {
                    inside = true; count++
                    for (k in words.indices) if (r shr k and 1 == 0 && (starts(b, i, to, words[k], 0) || loose && words[k].length > 4 && slip(b, i, to, words[k]))) r = r or (1 shl k)
                }
                i++
            }
            return r or (count shl 8)
        }
        fun starts(b: ByteArray, from: Int, to: Int, w: String, at: Int): Boolean {
            var i = from; var k = at
            while (k < w.length) { if (i >= to) return false; val c = PLAIN[b[i++].toInt() and 255].toInt(); if (c == 1) continue; if (c != w[k].code) return false; k++ }
            return true
        }
        /** Tek harf yanlış, eksik ya da fazla yazılmış. İlk harf doğru olmalı. */
        fun slip(b: ByteArray, from: Int, to: Int, w: String): Boolean {
            var i = from; var k = 0
            while (k < w.length && i < to) { val c = PLAIN[b[i].toInt() and 255].toInt(); if (c == 1) { i++; continue }; if (c != w[k].code) break; i++; k++ }
            return k > 0 && (starts(b, i + 1, to, w, k + 1) || starts(b, i, to, w, k + 1) || starts(b, i + 1, to, w, k))
        }
    }
}
