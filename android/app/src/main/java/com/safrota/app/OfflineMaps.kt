package com.safrota.app

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

private const val STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
private const val TILES_URL = "https://tiles.openfreemap.org/planet"

sealed interface OfflineState {
    data class Downloading(val percent: Int) : OfflineState
    data class Ready(val megabytes: Long) : OfflineState
    data class Failed(val message: String) : OfflineState
}

@Serializable private data class TileJson(val tiles: List<String>)

/** Şehir haritalarını telefona indirir. OpenFreeMap sınırı: indirme başına 3.000 karo ve 50 MB. */
class OfflineMaps(private val context: Context) {
    private val _state = MutableStateFlow<Map<String, OfflineState>>(emptyMap())
    val state: StateFlow<Map<String, OfflineState>> = _state
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version
    private val manager = OfflineManager.getInstance(context)
    private val regions = HashMap<String, OfflineRegion>()
    private val pendingTiles = HashMap<String, String>()
    private val listed = CompletableDeferred<Unit>()
    private val prefs = context.getSharedPreferences("harita", Context.MODE_PRIVATE)

    init {
        manager.setOfflineMapboxTileCountLimit(TILE_LIMIT * 40)
        manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                offlineRegions?.forEach { r ->
                    val id = String(r.metadata)
                    regions[id] = r
                    r.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                        override fun onStatus(status: OfflineRegionStatus?) { if (status?.isComplete == true) put(id, ready(status)) else observe(id, r) }
                        override fun onError(error: String?) = fail(id, error)
                    })
                }
                listed.complete(Unit)
            }
            override fun onError(error: String) {
                listed.complete(Unit)
            }
        })
    }

    private suspend fun fetchTilesUrl(): String? = withContext(Dispatchers.IO) {
        val fetched = runCatching {
            val c = (URL(TILES_URL).openConnection() as HttpURLConnection).apply { connectTimeout = 2_000; readTimeout = 2_000 }
            try {
                AppJson.decodeFromString<TileJson>(c.inputStream.bufferedReader().use { it.readText() }).tiles.first()
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        if (fetched != null) prefs.edit().putString("tiles", fetched).putLong("tiles_at", System.currentTimeMillis()).apply()
        fetched
    }

    suspend fun download(city: City) {
        prefs.edit().remove("skip_${city.id}").apply()
        listed.await()
        val latestUrl = fetchTilesUrl() ?: prefs.getString("tiles", null)
        withContext(Dispatchers.Main.immediate) {
            startDownload(city, latestUrl)
        }
    }

    private fun startDownload(city: City, tilesUrl: String?) {
        if (_state.value[city.id] is OfflineState.Downloading) return
        put(city.id, OfflineState.Downloading(0))
        regions[city.id]?.let {
            if (tilesUrl != null) pendingTiles[city.id] = tilesUrl
            return observe(city.id, it)
        }
        val definition = OfflineTilePyramidRegionDefinition(STYLE_URL, area(city), 0.0, 14.0, context.resources.displayMetrics.density)
        manager.createOfflineRegion(definition, city.id.toByteArray(), object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(offlineRegion: OfflineRegion) {
                if (prefs.getBoolean("skip_${city.id}", false)) {
                    offlineRegion.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                        override fun onDelete() = Unit
                        override fun onError(error: String) = Unit
                    })
                    _state.update { it - city.id }
                    return
                }
                regions[city.id] = offlineRegion
                if (tilesUrl != null) pendingTiles[city.id] = tilesUrl
                observe(city.id, offlineRegion)
            }
            override fun onError(error: String) = fail(city.id, error)
        })
    }

    /** Wi-Fi bağlıyken seçili şehrin haritasını indirir; indiriliyse haftalık sürüm kontrolü yapıp yeniler. */
    suspend fun autoSync(city: City) {
        if (city.id == "tcdd" || !isUnmeteredWifi(context)) return
        listed.await()
        if (prefs.getBoolean("skip_${city.id}", false)) return
        if (_state.value[city.id] is OfflineState.Downloading) return
        val now = System.currentTimeMillis()
        val hasRegion = city.id in regions
        val latestUrl = if (!hasRegion) {
            val cached = prefs.getString("tiles", null)
            if (cached != null && now - prefs.getLong("tiles_at", 0L) < TILES_CACHE_MS) cached else fetchTilesUrl()
        } else {
            val lastCheck = prefs.getLong("check_at_${city.id}", 0L)
            val savedAt = prefs.getLong("tiles_at_${city.id}", 0L)
            if (now - lastCheck < CHECK_INTERVAL_MS || (savedAt > 0L && now - savedAt < UPDATE_INTERVAL_MS)) return
            prefs.edit().putLong("check_at_${city.id}", now).apply()
            fetchTilesUrl()
        }
        withContext(Dispatchers.Main.immediate) {
            if (prefs.getBoolean("skip_${city.id}", false) || !isUnmeteredWifi(context) || _state.value[city.id] is OfflineState.Downloading) return@withContext
            val existing = regions[city.id]
            if (existing == null) {
                startDownload(city, latestUrl)
            } else {
                val savedUrl = prefs.getString("tiles_${city.id}", null)
                if (latestUrl != null && latestUrl != savedUrl) {
                    existing.setObserver(null)
                    existing.setDownloadState(OfflineRegion.STATE_INACTIVE)
                    existing.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                        override fun onDelete() {
                            regions.remove(city.id)
                            pendingTiles.remove(city.id)
                            prefs.edit().remove("tiles_${city.id}").remove("tiles_at_${city.id}").apply()
                            _state.update { it - city.id }
                            if (!prefs.getBoolean("skip_${city.id}", false) && isUnmeteredWifi(context)) startDownload(city, latestUrl)
                        }
                        override fun onError(error: String) = Unit
                    })
                }
            }
        }
    }

    fun delete(id: String) {
        prefs.edit().putBoolean("skip_$id", true).apply()
        pendingTiles.remove(id)
        val r = regions[id] ?: return
        r.setObserver(null)
        r.setDownloadState(OfflineRegion.STATE_INACTIVE)
        r.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
            override fun onDelete() {
                regions.remove(id)
                prefs.edit().remove("tiles_$id").remove("tiles_at_$id").apply()
                _state.update { it - id }
            }
            override fun onError(error: String) = fail(id, error)
        })
    }

    /** Şehir merkezinden başlayıp karo sınırına sığan en geniş alan. */
    private fun area(city: City): LatLngBounds {
        val (lat, lon) = city.center
        var s = lat - 0.05; var n = lat + 0.05; var w = lon - 0.06; var e = lon + 0.06
        val b = city.bounds // güney, batı, kuzey, doğu
        while (true) {
            fun lo(v: Double, i: Int) = if (b.size == 4) max(v, b[i] - 0.02) else v
            fun hi(v: Double, i: Int) = if (b.size == 4) min(v, b[i] + 0.02) else v
            val s2 = min(s, lo(s - 0.02, 0)); val w2 = min(w, lo(w - 0.025, 1)); val n2 = max(n, hi(n + 0.02, 2)); val e2 = max(e, hi(e + 0.025, 3))
            if ((s2 == s && w2 == w && n2 == n && e2 == e) || tiles(s2, w2, n2, e2) > TILE_LIMIT - 200) break
            s = s2; w = w2; n = n2; e = e2
        }
        return LatLngBounds.from(n, e, s, w)
    }

    private fun tiles(s: Double, w: Double, n: Double, e: Double): Long {
        var total = 0L
        for (z in 0..14) {
            val k = (1 shl z).toDouble()
            fun x(lon: Double) = floor((lon + 180) / 360 * k).toLong()
            fun y(lat: Double) = Math.toRadians(lat).let { floor((1 - ln(tan(it) + 1 / cos(it)) / PI) / 2 * k).toLong() }
            total += (x(e) - x(w) + 1) * (y(s) - y(n) + 1)
        }
        return total
    }

    private fun observe(id: String, r: OfflineRegion) {
        r.setObserver(object : OfflineRegion.OfflineRegionObserver {
            override fun onStatusChanged(status: OfflineRegionStatus) {
                if (status.isComplete) {
                    r.setDownloadState(OfflineRegion.STATE_INACTIVE)
                    val committed = pendingTiles.remove(id) ?: prefs.getString("tiles", null)
                    prefs.edit().apply {
                        if (committed != null) putString("tiles_$id", committed)
                        putLong("tiles_at_$id", System.currentTimeMillis())
                    }.apply()
                    _version.update { it + 1 }
                    put(id, ready(status))
                } else if (status.requiredResourceCount > 0) {
                    put(id, OfflineState.Downloading((100 * status.completedResourceCount / status.requiredResourceCount).toInt().coerceAtMost(99)))
                }
            }
            // Kopan bağlantıda MapLibre kendisi yeniden dener; indirme sürer.
            override fun onError(error: OfflineRegionError) = Unit
            override fun mapboxTileCountLimitExceeded(limit: Long) {
                r.setDownloadState(OfflineRegion.STATE_INACTIVE)
                fail(id, "Telefondaki harita sınırı doldu")
            }
        })
        r.setDownloadState(OfflineRegion.STATE_ACTIVE)
    }

    private fun put(id: String, s: OfflineState) = _state.update { it + (id to s) }
    private fun ready(s: OfflineRegionStatus) = OfflineState.Ready(max(1, s.completedResourceSize / 1_000_000))
    private fun fail(id: String, message: String?) = put(id, OfflineState.Failed(message ?: "Bilinmeyen hata"))

    /**
     * Uygulamadaki stil. Karo adresi haftalık değişiyor; internet yokken indirilen
     * karoların bulunabilmesi için son bilinen adres stile sabitlenir.
     */
    suspend fun style(dark: Boolean, city: String?, look: String = "auto"): String = withContext(Dispatchers.IO) {
        val useDark = when (look) { "light" -> false; "dark", "satellite" -> true; else -> dark }
        val raw = context.assets.open(if (useDark) "harita-koyu.json" else "harita-acik.json").bufferedReader().use { it.readText() }
        // Çevrimdışı indirilen şehrin kayıtlı karo adresi varsa ağa çıkmadan doğrudan diskteki karolar kullanılır.
        val cityTiles = city?.let { prefs.getString("tiles_$it", null) }
        val known = cityTiles ?: prefs.getString("tiles", null)
        val cachedFresh = known != null && System.currentTimeMillis() - prefs.getLong("tiles_at", 0L) < TILES_CACHE_MS
        val tiles = if (cityTiles != null || cachedFresh) {
            known
        } else {
            fetchTilesUrl() ?: known
        }
        val base = if (tiles != null) {
            raw.replace("\"url\":\"$TILES_URL\"", "\"maxzoom\":14,\"attribution\":\"OpenFreeMap © OpenMapTiles © OpenStreetMap\",\"tiles\":[\"$tiles\"]")
        } else raw
        if (look != "satellite") return@withContext base
        satelliteStyle(base)
    }

    private fun satelliteStyle(baseJson: String): String {
        val root = AppJson.parseToJsonElement(baseJson).jsonObject
        val oldSources = root["sources"]?.jsonObject ?: return baseJson
        val oldLayers = root["layers"]?.jsonArray ?: return baseJson
        val sources = buildJsonObject {
            for ((k, v) in oldSources) put(k, v)
            put("satellite", buildJsonObject {
                put("type", JsonPrimitive("raster"))
                put("tiles", buildJsonArray { add(JsonPrimitive(SATELLITE_URL)) })
                put("tileSize", JsonPrimitive(256))
                put("maxzoom", JsonPrimitive(19))
                put("attribution", JsonPrimitive("Powered by <a href=\"https://www.esri.com\">Esri</a> | Source: Esri, Maxar, Earthstar Geographics, and the GIS User Community"))
            })
        }
        val layers = buildJsonArray {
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
        val updated = buildJsonObject {
            for ((k, v) in root) when (k) {
                "sources" -> put(k, sources)
                "layers" -> put(k, layers)
                else -> put(k, v)
            }
        }
        return updated.toString()
    }

    private companion object {
        const val SATELLITE_URL = "https://services.arcgisonline.com/arcgis/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
        const val TILE_LIMIT = 2500L // 3.000 karo 58 MB tuttu; sınır 50 MB
        const val TILES_CACHE_MS = 6 * 3_600_000L
        const val CHECK_INTERVAL_MS = 24 * 3_600_000L
        const val UPDATE_INTERVAL_MS = 7 * 86_400_000L
    }
}
