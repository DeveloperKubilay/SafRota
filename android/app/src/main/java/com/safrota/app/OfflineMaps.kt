package com.safrota.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.max

private const val TILES_URL = "https://tiles.openfreemap.org/planet"
private const val SATELLITE_URL = "https://services.arcgisonline.com/arcgis/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"

sealed interface OfflineState {
    data class Downloading(val percent: Int) : OfflineState
    data class Ready(val megabytes: Long) : OfflineState
    data class Failed(val message: String) : OfflineState
}

@Serializable private data class TileJson(val tiles: List<String>)
@Serializable data class Province(val id: String, val plate: Int, val name: String, val bounds: List<Double>)

internal fun provinceOf(cityId: String?): String? = when (cityId) {
    null, "tcdd" -> null
    "safranbolu" -> "karabuk"
    "eregli" -> "zonguldak"
    else -> cityId
}

internal fun buildStyleJson(baseJson: String, localPmtilesPath: String?, onlineTilesUrl: String?, look: String): String {
    val root = AppJson.parseToJsonElement(baseJson).jsonObject
    val oldSources = root["sources"]?.jsonObject ?: return baseJson
    val oldLayers = root["layers"]?.jsonArray ?: return baseJson

    val vectorSource = when {
        localPmtilesPath != null -> buildJsonObject {
            put("type", JsonPrimitive("vector"))
            put("url", JsonPrimitive("pmtiles://file://$localPmtilesPath"))
            put("attribution", JsonPrimitive("© OpenStreetMap katkıcıları (ODbL)"))
        }
        onlineTilesUrl != null -> buildJsonObject {
            put("type", JsonPrimitive("vector"))
            put("maxzoom", JsonPrimitive(14))
            put("attribution", JsonPrimitive("OpenFreeMap © OpenMapTiles © OpenStreetMap"))
            put("tiles", buildJsonArray { add(JsonPrimitive(onlineTilesUrl)) })
        }
        else -> oldSources["openmaptiles"]
    }

    val sources = buildJsonObject {
        for ((k, v) in oldSources) {
            if (k == "openmaptiles" && vectorSource != null) put(k, vectorSource) else put(k, v)
        }
        if (look == "satellite") {
            put("satellite", buildJsonObject {
                put("type", JsonPrimitive("raster"))
                put("tiles", buildJsonArray { add(JsonPrimitive(SATELLITE_URL)) })
                put("tileSize", JsonPrimitive(256))
                put("maxzoom", JsonPrimitive(19))
                put("attribution", JsonPrimitive("Powered by <a href=\"https://www.esri.com\">Esri</a> | Source: Esri, Maxar, Earthstar Geographics, and the GIS User Community"))
            })
        }
    }

    val layers = if (look == "satellite") {
        buildJsonArray {
            val bg = oldLayers.firstOrNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.content == "background" }
            if (bg != null) add(bg)
            add(buildJsonObject {
                put("id", JsonPrimitive("satellite-imagery"))
                put("type", JsonPrimitive("raster"))
                put("source", JsonPrimitive("satellite"))
            })
            for (el in oldLayers) {
                val obj = el as? JsonObject ?: continue
                val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
                if (type == "symbol" || id.startsWith("boundary")) add(obj)
            }
        }
    } else {
        oldLayers
    }

    val updated = buildJsonObject {
        for ((k, v) in root) when (k) {
            "sources" -> put(k, sources)
            "layers" -> put(k, layers)
            else -> put(k, v)
        }
    }
    return updated.toString()
}

/**
 * Tam il haritalarını (PMTiles) GitHub Releases'tan isteğe bağlı indirir ve doğrudan diskten okur.
 * İndirilmemiş şehirlerde yalnız ekranda gezilen karolar OpenFreeMap'ten anlık çekilir.
 */
class OfflineMaps(private val context: Context) {
    private val _state = MutableStateFlow<Map<String, OfflineState>>(emptyMap())
    val state: StateFlow<Map<String, OfflineState>> = _state
    private val _catalog = MutableStateFlow<Map<String, MapPackInfo>>(emptyMap())
    val catalog: StateFlow<Map<String, MapPackInfo>> = _catalog
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version
    val provinces: List<Province> = runCatching {
        val raw = context.assets.open("iller.json").bufferedReader().use { it.readText() }
        val collator = java.text.Collator.getInstance(TR)
        AppJson.decodeFromString<List<Province>>(raw).sortedWith { a, b -> collator.compare(a.name, b.name) }
    }.getOrDefault(emptyList())

    private val mapsDir = File(context.filesDir, "maps")
    private val prefs = context.getSharedPreferences("harita_pmtiles", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    @Volatile private var catalogAt = 0L

    init {
        if (mapsDir.isDirectory) {
            val found = HashMap<String, OfflineState>()
            mapsDir.listFiles()?.forEach { f ->
                when {
                    f.name.endsWith(".tmp") -> f.delete()
                    f.name.endsWith(".pmtiles") && f.length() > 1024 -> {
                        val id = f.name.removeSuffix(".pmtiles")
                        found[id] = OfflineState.Ready(max(1L, f.length() / 1_000_000L))
                    }
                }
            }
            if (found.isNotEmpty()) _state.value = found
        }
        cleanupLegacyOfflineRegions()
    }

    private fun cleanupLegacyOfflineRegions() {
        if (prefs.getBoolean("migrated_pmtiles", false)) return
        runCatching {
            val manager = OfflineManager.getInstance(context)
            manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(offlineRegions: Array<OfflineRegion>?) {
                    if (offlineRegions.isNullOrEmpty()) {
                        prefs.edit().putBoolean("migrated_pmtiles", true).apply()
                        return
                    }
                    var remaining = offlineRegions.size
                    offlineRegions.forEach { region ->
                        region.setObserver(null)
                        region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                        region.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                            override fun onDelete() {
                                if (--remaining <= 0) prefs.edit().putBoolean("migrated_pmtiles", true).apply()
                            }
                            override fun onError(error: String) {
                                if (--remaining <= 0) prefs.edit().putBoolean("migrated_pmtiles", true).apply()
                            }
                        })
                    }
                }
                override fun onError(error: String) = Unit
            })
        }
    }

    private val VALID_ID = Regex("^[a-z0-9_-]+$")
    private fun checkId(id: String): String {
        require(VALID_ID.matches(id)) { "Geçersiz il kodu" }
        return id
    }
    private fun mapFile(id: String) = File(mapsDir, "${checkId(id)}.pmtiles")
    private fun newTmpFile(id: String) = File(mapsDir, "${checkId(id)}.${System.nanoTime()}.pmtiles.tmp")
    private fun deleteTmpFiles(id: String) {
        if (!mapsDir.isDirectory) return
        val prefix = "${checkId(id)}."
        mapsDir.listFiles { f -> f.isFile && f.name.endsWith(".pmtiles.tmp") && f.name.startsWith(prefix) }?.forEach { it.delete() }
    }
    private fun isCurrentJob(id: String, job: Job?): Boolean = synchronized(jobs) { job != null && jobs[id] === job }
    private fun updateIfCurrent(id: String, job: Job?, block: () -> Unit) {
        synchronized(jobs) {
            if (job != null && jobs[id] === job) block()
        }
    }

    private fun Province.contains(p: LatLon): Boolean =
        bounds.size == 4 && p.lat in (bounds[0] - 0.02)..(bounds[2] + 0.02) && p.lon in (bounds[1] - 0.02)..(bounds[3] + 0.02)

    private fun Province.bboxArea(): Double =
        if (bounds.size == 4) (bounds[2] - bounds[0]) * (bounds[3] - bounds[1]) else Double.MAX_VALUE

    fun provinceAt(me: LatLon?): Province? {
        if (me == null) return null
        return provinces.filter { it.contains(me) }.minByOrNull { it.bboxArea() }
    }

    fun activeProvinceId(cityId: String?, me: LatLon?): String? {
        if (cityId == "tcdd") return null
        val downloaded = _state.value.keys.filter { id -> VALID_ID.matches(id) && mapFile(id).let { it.isFile && it.length() > 1024 } }.toSet()
        if (downloaded.isEmpty()) return null
        val preferred = provinceOf(cityId)
        if (preferred != null) return preferred.takeIf { it in downloaded }
        if (me != null) {
            return provinces.filter { it.id in downloaded && it.contains(me) }.minByOrNull { it.bboxArea() }?.id
        }
        return null
    }

    private suspend fun fetchCatalog(): Map<String, MapPackInfo>? = withContext(Dispatchers.IO) {
        val fetched = runCatching {
            val c = openWithRedirects("$DATA_BASE_URL/manifest.json", 5_000, 10_000)
            try {
                if (c.responseCode !in 200..299) null
                else AppJson.decodeFromString<DataManifest>(c.inputStream.bufferedReader().use { it.readText() }).maps
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        if (fetched != null) {
            _catalog.value = fetched
            catalogAt = System.currentTimeMillis()
        }
        fetched
    }

    suspend fun loadCatalog(force: Boolean = false): Map<String, MapPackInfo> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && _catalog.value.isNotEmpty() && now - catalogAt < CATALOG_CACHE_MS) {
            return@withContext _catalog.value
        }
        fetchCatalog() ?: _catalog.value
    }

    suspend fun download(provinceId: String, prefetched: MapPackInfo? = null, silent: Boolean = false, onlyIfIdle: Boolean = false) {
        if (!VALID_ID.matches(provinceId)) return
        synchronized(jobs) {
            if (onlyIfIdle && (provinceId in jobs || !mapFile(provinceId).isFile)) return
            jobs.remove(provinceId)?.cancel()
            val job = scope.launch { downloadInternal(provinceId, prefetched, silent) }
            jobs[provinceId] = job
            job.invokeOnCompletion { synchronized(jobs) { if (jobs[provinceId] === job) jobs.remove(provinceId) } }
        }
    }

    private fun restoreExistingOrRemove(id: String) {
        val existing = mapFile(id)
        if (existing.isFile && existing.length() > 1024) {
            put(id, OfflineState.Ready(max(1L, existing.length() / 1_000_000L)))
        } else {
            _state.update { it - id }
        }
    }

    private suspend fun downloadInternal(id: String, prefetched: MapPackInfo?, silent: Boolean) {
        val myJob = coroutineContext[Job]
        val dest = mapFile(id)
        val tmp = newTmpFile(id)
        val hasExisting = dest.isFile && dest.length() > 1024
        if (!silent) updateIfCurrent(id, myJob) { put(id, OfflineState.Downloading(0)) }
        val info = prefetched ?: loadCatalog(force = true)[id]
        if (!coroutineContext.isActive || !isCurrentJob(id, myJob)) return
        if (info == null || info.url.isBlank()) {
            updateIfCurrent(id, myJob) {
                if (hasExisting) restoreExistingOrRemove(id)
                else if (!silent) fail(id, "Bu il için harita paketi henüz yayınlanmadı.")
            }
            return
        }
        if (info.sha256.isBlank()) {
            updateIfCurrent(id, myJob) {
                if (hasExisting) restoreExistingOrRemove(id)
                else fail(id, "Doğrulama kodu eksik.")
            }
            return
        }
        if (silent) updateIfCurrent(id, myJob) { put(id, OfflineState.Downloading(0)) }
        mapsDir.mkdirs()
        try {
            val conn = openWithRedirects(info.url, 10_000, 30_000)
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var lastPct = 0
            try {
                if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
                val total = if (info.bytes > 0) info.bytes else conn.contentLengthLong.coerceAtLeast(0L)
                conn.inputStream.buffered(32 * 1024).use { input ->
                    tmp.outputStream().buffered(32 * 1024).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (!coroutineContext.isActive || !isCurrentJob(id, myJob)) throw CancellationException()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (!coroutineContext.isActive || !isCurrentJob(id, myJob)) throw CancellationException()
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                            written += n
                            if (total > 0) {
                                val pct = ((written * 100) / total).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    if (coroutineContext.isActive) updateIfCurrent(id, myJob) { put(id, OfflineState.Downloading(pct)) }
                                }
                            }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            if (!coroutineContext.isActive || !isCurrentJob(id, myJob)) throw CancellationException()
            if (tmp.length() <= 1024) throw IOException("Dosya eksik indi.")
            val head = ByteArray(7)
            val readHead = tmp.inputStream().use { it.read(head) }
            if (readHead != 7 || String(head, Charsets.US_ASCII) != "PMTiles") {
                throw IOException("Harita dosyası geçersiz.")
            }
            val actual = digest.digest().toHex()
            if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                throw IOException("Doğrulama başarısız.")
            }
            val committed = synchronized(jobs) {
                if (!coroutineContext.isActive || jobs[id] !== myJob) return@synchronized false
                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                }
                prefs.edit().putLong("v_$id", info.v).apply()
                put(id, OfflineState.Ready(max(1L, dest.length() / 1_000_000L)))
                _version.update { it + 1 }
                true
            }
            if (!committed) tmp.delete()
        } catch (e: CancellationException) {
            if (tmp.exists()) tmp.delete()
            updateIfCurrent(id, myJob) { restoreExistingOrRemove(id) }
            throw e
        } catch (e: IOException) {
            if (tmp.exists()) tmp.delete()
            updateIfCurrent(id, myJob) {
                if (dest.isFile && dest.length() > 1024) {
                    restoreExistingOrRemove(id)
                } else {
                    val msg = when (e) {
                        is java.net.UnknownHostException, is java.net.NoRouteToHostException -> "İnternet bağlantısı yok."
                        is java.net.SocketTimeoutException -> "Bağlantı zaman aşımına uğradı."
                        else -> e.message ?: "İndirme başarısız."
                    }
                    fail(id, msg)
                }
            }
        } catch (_: Exception) {
            if (tmp.exists()) tmp.delete()
            updateIfCurrent(id, myJob) {
                if (dest.isFile && dest.length() > 1024) restoreExistingOrRemove(id)
                else fail(id, "Harita indirilemedi.")
            }
        }
    }

    /** Yalnız kullanıcının daha önce elle indirdiği il varsa Wi-Fi bağlıyken güncel sürümü kontrol eder. */
    suspend fun refreshDownloaded(cityId: String?, me: LatLon?) {
        val id = activeProvinceId(cityId, me) ?: return
        if (!mapFile(id).isFile || !isUnmeteredWifi(context)) return
        if (_state.value[id] is OfflineState.Downloading) return
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("check_at_$id", 0L) < CHECK_INTERVAL_MS) return
        val catalog = fetchCatalog() ?: return
        if (catalog.isEmpty()) return
        if (!mapFile(id).isFile || _state.value[id] is OfflineState.Downloading) return
        prefs.edit().putLong("check_at_$id", now).apply()
        val info = catalog[id] ?: return
        if (info.v > prefs.getLong("v_$id", 0L) && isUnmeteredWifi(context)) {
            download(id, prefetched = info, silent = true, onlyIfIdle = true)
        }
    }

    fun cancelDownload(id: String) {
        if (!VALID_ID.matches(id)) return
        synchronized(jobs) {
            jobs.remove(id)?.cancel()
            deleteTmpFiles(id)
            restoreExistingOrRemove(id)
        }
    }

    fun delete(id: String) {
        if (!VALID_ID.matches(id)) return
        synchronized(jobs) {
            jobs.remove(id)?.cancel()
            mapFile(id).delete()
            deleteTmpFiles(id)
            prefs.edit().remove("v_$id").apply()
            _state.update { it - id }
            _version.update { it + 1 }
        }
    }

    fun close() {
        scope.cancel()
    }

    private suspend fun fetchTilesUrl(): String? = withContext(Dispatchers.IO) {
        val fetched = runCatching {
            val c = openWithRedirects(TILES_URL, 2_000, 2_000)
            try {
                if (c.responseCode !in 200..299) null
                else AppJson.decodeFromString<TileJson>(c.inputStream.bufferedReader().use { it.readText() }).tiles.firstOrNull()?.takeIf { it.startsWith("https://", ignoreCase = true) }
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        if (fetched != null) prefs.edit().putString("tiles", fetched).putLong("tiles_at", System.currentTimeMillis()).apply()
        fetched
    }

    /** Uygulamadaki stil. İlin PMTiles dosyası telefonda varsa ağa çıkmadan doğrudan diskten okunur. */
    suspend fun style(dark: Boolean, city: String?, look: String = "auto", me: LatLon? = null): String = withContext(Dispatchers.IO) {
        val useDark = when (look) { "light" -> false; "dark", "satellite" -> true; else -> dark }
        val raw = context.assets.open(if (useDark) "harita-koyu.json" else "harita-acik.json").bufferedReader().use { it.readText() }
        val local = activeProvinceId(city, me)?.let(::mapFile)?.takeIf { it.isFile && it.length() > 1024 }
        if (local != null) {
            return@withContext buildStyleJson(raw, local.absolutePath, null, look)
        }
        val known = prefs.getString("tiles", null)
        val cachedFresh = known != null && System.currentTimeMillis() - prefs.getLong("tiles_at", 0L) < TILES_CACHE_MS
        val tiles = if (cachedFresh) known else fetchTilesUrl() ?: known
        buildStyleJson(raw, null, tiles, look)
    }

    private fun put(id: String, s: OfflineState) = _state.update { it + (id to s) }
    private fun fail(id: String, message: String) = put(id, OfflineState.Failed(message))

    private companion object {
        const val CATALOG_CACHE_MS = 10 * 60_000L
        const val TILES_CACHE_MS = 6 * 3_600_000L
        const val CHECK_INTERVAL_MS = 24 * 3_600_000L
    }
}
