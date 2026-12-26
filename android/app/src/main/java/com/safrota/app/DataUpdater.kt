package com.safrota.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

private const val BASE_URL = "https://raw.githubusercontent.com/DeveloperKubilay/SafRota/server"
const val BUNDLED_DATA_VERSION = 20261225L

@Serializable data class PackInfo(val v: Long, val file: String, val sha256: String = "")
@Serializable data class DataManifest(val packs: Map<String, PackInfo> = emptyMap())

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

/** Zip içeriğini Zip Slip korumalı ve atomik (.tmp -> rename) olarak çıkarır. */
internal fun extractZipSafely(zipFile: File, targetDir: File) {
    targetDir.mkdirs()
    val canonicalTarget = targetDir.canonicalPath + File.separator
    ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
            if (!entry.isDirectory) {
                val out = File(targetDir, entry.name)
                if (!out.canonicalPath.startsWith(canonicalTarget)) {
                    throw IOException("Geçersiz arşiv yolu: ${entry.name}")
                }
                val parent = out.parentFile ?: targetDir
                parent.mkdirs()
                val tmp = File(parent, "${out.name}.tmp")
                try {
                    tmp.outputStream().buffered().use { zis.copyTo(it) }
                    if (!tmp.renameTo(out)) {
                        out.delete()
                        if (!tmp.renameTo(out)) throw IOException("Dosya taşınamadı: ${out.name}")
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }
}

/** GitHub'daki server dalından (veya Releases bağlantılarından) sefer ve yer verilerini yeniler. */
class DataUpdater(private val context: Context) {
    private val _state = MutableStateFlow<DataUpdateState>(DataUpdateState.Idle)
    val state: StateFlow<DataUpdateState> = _state
    private val cepDir = File(context.filesDir, "cep")
    private val prefs = context.getSharedPreferences("veri_ota", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    /** Yarım kalmış geçici indirme ve çıkarma artıklarını siler. */
    fun cleanTemp() {
        runCatching {
            if (cepDir.isDirectory) {
                cepDir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.forEach { it.delete() }
            }
            context.cacheDir.listFiles { f -> f.name.startsWith("ota_") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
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
                val c = (URL("$BASE_URL/manifest.json").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 10_000
                    instanceFollowRedirects = true
                }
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
                throw e
            } catch (_: Exception) {
                _state.value = if (force) DataUpdateState.Failed("Güncelleme sunucusuna ulaşılamadı.") else DataUpdateState.Idle
                return@withLock false
            }

            val manifest = runCatching { AppJson.decodeFromString<DataManifest>(manifestText) }.getOrNull() ?: run {
                _state.value = if (force) DataUpdateState.Failed("Güncelleme listesi okunamadı.") else DataUpdateState.Idle
                return@withLock false
            }
            prefs.edit().putLong(cityKey, now).apply { if (wifi) putLong("checked_wifi_at", now) }.apply()

            val targets = buildList {
                add("cities")
                if (!cityId.isNullOrBlank()) add(cityId)
                if (wifi) {
                    add("yer")
                    add("yol")
                }
            }

            var updated = 0
            for (pack in targets) {
                val info = manifest.packs[pack] ?: continue
                if (info.file.isBlank() || info.v <= prefs.getLong("v_$pack", BUNDLED_DATA_VERSION)) continue
                _state.value = DataUpdateState.Downloading
                val tmpZip = File(context.cacheDir, "ota_$pack.zip.tmp")
                val packUrl = if (info.file.startsWith("https://")) info.file else "$BASE_URL/${info.file}"
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    val c = (URL(packUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8_000
                        readTimeout = 60_000
                        instanceFollowRedirects = true
                    }
                    try {
                        if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                        c.inputStream.buffered().use { input ->
                            tmpZip.outputStream().buffered().use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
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
                    if (info.sha256.isNotBlank()) {
                        val actual = digest.digest().toHex()
                        if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                            throw IOException("Doğrulama başarısız")
                        }
                    }
                    extractZipSafely(tmpZip, cepDir)
                    prefs.edit().putLong("v_$pack", info.v).apply()
                    updated++
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (force) {
                        _state.value = DataUpdateState.Failed("Güncel veriler indirilemedi.")
                        return@withLock updated > 0
                    }
                } finally {
                    if (tmpZip.exists()) tmpZip.delete()
                }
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
