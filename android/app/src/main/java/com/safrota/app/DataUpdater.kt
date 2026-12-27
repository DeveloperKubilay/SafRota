package com.safrota.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

internal const val DATA_BASE_URL = "https://raw.githubusercontent.com/DeveloperKubilay/SafRota/server"
const val BUNDLED_DATA_VERSION = 20261225L

@Serializable data class PackInfo(val v: Long, val file: String, val sha256: String = "")
@Serializable data class MapPackInfo(val v: Long, val url: String, val bytes: Long = 0, val sha256: String = "")
@Serializable data class DataManifest(
    val packs: Map<String, PackInfo> = emptyMap(),
    val maps: Map<String, MapPackInfo> = emptyMap(),
)

sealed interface DataUpdateState {
    data object Idle : DataUpdateState
    data object Checking : DataUpdateState
    data object Downloading : DataUpdateState
    data object Updated : DataUpdateState
    data object UpToDate : DataUpdateState
    data class Failed(val message: String) : DataUpdateState
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

internal fun isUnmeteredWifi(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
}

internal fun openWithRedirects(startUrl: String, connectMs: Int, readMs: Int): HttpURLConnection {
    var current = startUrl
    repeat(6) {
        if (!current.startsWith("https://", ignoreCase = true)) {
            throw IOException("Güvensiz bağlantı engellendi.")
        }
        val c = (URL(current).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "SafRota/${BuildConfig.VERSION_NAME}")
        }
        val code = try {
            c.responseCode
        } catch (e: Throwable) {
            c.disconnect()
            throw e
        }
        if (code in setOf(301, 302, 303, 307, 308)) {
            val next = try {
                c.getHeaderField("Location")
            } finally {
                c.disconnect()
            }
            if (next.isNullOrBlank()) throw IOException("Yönlendirme adresi boş.")
            current = URL(URL(current), next).toString()
        } else {
            return c
        }
    }
    throw IOException("Çok fazla yönlendirme.")
}

/** Zip içeriğini önce geçici klasöre çıkarır, tüm dosyalar doğrulanınca atomik olarak hedefe taşır. */
internal fun extractZipSafely(zipFile: File, targetDir: File) {
    targetDir.mkdirs()
    val stage = File(targetDir.parentFile ?: targetDir, "cep_stage_${System.nanoTime()}")
    stage.mkdirs()
    val canonicalStage = stage.canonicalPath + File.separator
    val stagedFiles = ArrayList<Pair<String, File>>()
    var entryCount = 0
    var totalBytes = 0L
    val maxEntries = 50_000
    val maxBytes = 500L * 1024 * 1024
    try {
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (++entryCount > maxEntries) throw IOException("Arşiv çok fazla dosya içeriyor.")
                if (!entry.isDirectory) {
                    val out = File(stage, entry.name)
                    if (!out.canonicalPath.startsWith(canonicalStage)) {
                        throw IOException("Geçersiz arşiv yolu: ${entry.name}")
                    }
                    (out.parentFile ?: stage).mkdirs()
                    out.outputStream().buffered().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            totalBytes += n
                            if (totalBytes > maxBytes) throw IOException("Arşiv boyut sınırını aştı.")
                            output.write(buf, 0, n)
                        }
                    }
                    stagedFiles.add(entry.name to out)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        if (stagedFiles.isEmpty()) throw IOException("Boş veri paketi.")
        val canonicalTarget = targetDir.canonicalPath + File.separator
        for ((relName, staged) in stagedFiles) {
            val dest = File(targetDir, relName)
            if (!dest.canonicalPath.startsWith(canonicalTarget)) {
                throw IOException("Geçersiz hedef yolu: $relName")
            }
            (dest.parentFile ?: targetDir).mkdirs()
            if (!staged.renameTo(dest)) {
                dest.delete()
                if (!staged.renameTo(dest)) {
                    val tmp = File(dest.parentFile ?: targetDir, "${dest.name}.tmp")
                    try {
                        staged.copyTo(tmp, overwrite = true)
                        if (!tmp.renameTo(dest)) {
                            dest.delete()
                            if (!tmp.renameTo(dest)) throw IOException("Dosya taşınamadı: ${dest.name}")
                        }
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
            }
        }
    } finally {
        stage.deleteRecursively()
    }
}

/** GitHub'daki server dalından (veya Releases bağlantılarından) sefer ve yer verilerini yeniler. */
class DataUpdater(private val context: Context) {
    private val _state = MutableStateFlow<DataUpdateState>(DataUpdateState.Idle)
    val state: StateFlow<DataUpdateState> = _state
    private val cepDir = File(context.filesDir, "cep")
    private val prefs = context.getSharedPreferences("veri_ota", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    /** Yarım kalmış geçici artıkları ve APK sürümü yükseldiyse eski OTA dosyalarını temizler. */
    suspend fun cleanTemp() = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val prevBundled = prefs.getLong("bundled_v", 0L)
                if (prevBundled < BUNDLED_DATA_VERSION) {
                    val stalePacks = prefs.all.filter { (k, v) -> k.startsWith("v_") && (v as? Long ?: 0L) <= BUNDLED_DATA_VERSION }.keys.map { it.removePrefix("v_") }
                    val hasNewer = prefs.all.any { (k, v) -> k.startsWith("v_") && (v as? Long ?: 0L) > BUNDLED_DATA_VERSION }
                    if (!hasNewer && cepDir.isDirectory) {
                        cepDir.deleteRecursively()
                    } else if (cepDir.isDirectory) {
                        for (pack in stalePacks) {
                            when (pack) {
                                "cities" -> File(cepDir, "cities.z").delete()
                                "yer", "yol" -> File(cepDir, pack).deleteRecursively()
                                else -> cepDir.listFiles { f -> f.isFile && (f.name == "$pack.cep" || f.name.startsWith("${pack}_")) }?.forEach { it.delete() }
                            }
                        }
                    }
                    val ed = prefs.edit().putLong("bundled_v", BUNDLED_DATA_VERSION)
                    stalePacks.forEach { ed.remove("v_$it") }
                    ed.apply()
                }
                if (cepDir.isDirectory) {
                    cepDir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.forEach { it.delete() }
                }
                context.cacheDir.listFiles { f -> f.name.startsWith("ota_") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
                context.filesDir.listFiles { f -> f.isDirectory && f.name.startsWith("cep_stage_") }?.forEach { it.deleteRecursively() }
            }
        }
    }

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun sync(cityId: String?, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val wifi = isUnmeteredWifi(context)
            val cityKey = "checked_at_${cityId ?: "global"}"
            val cityDue = now - prefs.getLong(cityKey, 0L) >= CHECK_INTERVAL_MS
            val wifiDue = wifi && now - prefs.getLong("checked_wifi_at", 0L) >= CHECK_INTERVAL_MS
            if (!force && !cityDue && !wifiDue) return@withLock false
            if (!hasInternet()) {
                if (force) _state.value = DataUpdateState.Failed("İnternet bağlantısı yok.")
                return@withLock false
            }
            _state.value = DataUpdateState.Checking
            val manifestText = try {
                val c = openWithRedirects("$DATA_BASE_URL/manifest.json", 5_000, 10_000)
                try {
                    when (c.responseCode) {
                        404 -> {
                            prefs.edit().putLong(cityKey, now).apply { if (wifi) putLong("checked_wifi_at", now) }.apply()
                            _state.value = if (force) DataUpdateState.UpToDate else DataUpdateState.Idle
                            return@withLock false
                        }
                        in 200..299 -> c.inputStream.bufferedReader().use { it.readText() }
                        else -> throw IOException("HTTP ${c.responseCode}")
                    }
                } finally {
                    c.disconnect()
                }
            } catch (e: CancellationException) {
                _state.value = DataUpdateState.Idle
                throw e
            } catch (_: Exception) {
                _state.value = if (force) DataUpdateState.Failed("Güncelleme sunucusuna ulaşılamadı.") else DataUpdateState.Idle
                return@withLock false
            }

            val manifest = runCatching { AppJson.decodeFromString<DataManifest>(manifestText) }.getOrNull() ?: run {
                _state.value = if (force) DataUpdateState.Failed("Güncelleme listesi okunamadı.") else DataUpdateState.Idle
                return@withLock false
            }

            val targets = buildList {
                add("cities")
                if (!cityId.isNullOrBlank()) add(cityId)
                if (wifi) {
                    add("yer")
                    add("yol")
                }
            }

            var updated = 0
            var hadFailure = false
            for (pack in targets) {
                val info = manifest.packs[pack] ?: continue
                if (info.file.isBlank() || info.v <= prefs.getLong("v_$pack", BUNDLED_DATA_VERSION)) continue
                _state.value = DataUpdateState.Downloading
                val tmpZip = File(context.cacheDir, "ota_$pack.zip.tmp")
                val packUrl = if (info.file.startsWith("https://", ignoreCase = true)) info.file else "$DATA_BASE_URL/${info.file}"
                try {
                    if (info.sha256.isBlank()) throw IOException("Doğrulama kodu eksik.")
                    val digest = MessageDigest.getInstance("SHA-256")
                    val c = openWithRedirects(packUrl, 8_000, 60_000)
                    try {
                        if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                        c.inputStream.buffered().use { input ->
                            tmpZip.outputStream().buffered().use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    if (!coroutineContext.isActive) throw CancellationException()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    digest.update(buf, 0, n)
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                    } finally {
                        c.disconnect()
                    }
                    val actual = digest.digest().toHex()
                    if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                        throw IOException("Doğrulama başarısız")
                    }
                    extractZipSafely(tmpZip, cepDir)
                    prefs.edit().putLong("v_$pack", info.v).apply()
                    updated++
                } catch (e: CancellationException) {
                    _state.value = DataUpdateState.Idle
                    throw e
                } catch (_: Exception) {
                    hadFailure = true
                    if (force) {
                        _state.value = DataUpdateState.Failed("Güncel veriler indirilemedi.")
                        return@withLock updated > 0
                    }
                } finally {
                    if (tmpZip.exists()) tmpZip.delete()
                }
            }

            if (!hadFailure) {
                prefs.edit().putLong(cityKey, now).apply { if (wifi) putLong("checked_wifi_at", now) }.apply()
            }

            _state.value = when {
                updated > 0 -> DataUpdateState.Updated
                force -> DataUpdateState.UpToDate
                else -> DataUpdateState.Idle
            }
            updated > 0
        }
    }

    private companion object {
        const val CHECK_INTERVAL_MS = 24 * 3_600_000L
    }
}
