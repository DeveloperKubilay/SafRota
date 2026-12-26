package com.safrota.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** Google servislerine bağlı kalmadan konum. */
class Locator(private val context: Context) {
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    fun allowed() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** Konum neden kullanılamıyor; her şey yolundaysa null. */
    fun need(): String? = when {
        !allowed() -> "Konum izni verilmedi. Yakındaki durakları ve inme uyarılarını kullanmak için izin verin."
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED -> "Yalnızca yaklaşık konum açık. İneceğiniz durağı algılamak için tam konum gerekiyor."
        !enabled() -> "Konum servisi kapalı."
        else -> null
    }

    fun enabled() = providers().isNotEmpty()

    private fun fine() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun providers(): List<String> {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            if (fine()) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        return wanted.filter { it in manager.allProviders && manager.isProviderEnabled(it) }
    }

    @SuppressLint("MissingPermission")
    fun updates(everyMs: Long): Flow<Location> = callbackFlow {
        if (!allowed()) { close(); return@callbackFlow }
        var retry: () -> Unit = {}
        val listener = object : LocationListener {
            override fun onLocationChanged(l: Location) { trySend(l) }
            // Konum sonradan açılırsa takip kendiliğinden sürer.
            override fun onProviderEnabled(p: String) { retry() }
            override fun onProviderDisabled(p: String) = Unit
            @Deprecated("Eski Android sürümleri çağırır") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) = Unit
        }
        val active = providers()
        val known = manager.allProviders
        // Birleşik sağlayıcı varsa o yeter; hepsini açmak pili boşa harcar.
        val use = if (Build.VERSION.SDK_INT >= 31 && (LocationManager.FUSED_PROVIDER in active || active.isEmpty() && LocationManager.FUSED_PROVIDER in known)) listOf(LocationManager.FUSED_PROVIDER)
            else buildList { if (fine()) add(LocationManager.GPS_PROVIDER); add(LocationManager.NETWORK_PROVIDER) }.filter { it in known }
        for (p in active) runCatching { manager.getLastKnownLocation(p) }.getOrNull()?.takeIf { System.currentTimeMillis() - it.time < 120_000 }?.let { trySend(it) }
        fun subscribe() { for (p in use) runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                // Varsayılan kalite uydu alıcısını açmaz; durak bulmak için yüksek doğruluk gerekir.
                val request = LocationRequest.Builder(everyMs).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build()
                manager.requestLocationUpdates(p, request, context.mainExecutor, listener)
            } else manager.requestLocationUpdates(p, everyMs, 0f, listener, Looper.getMainLooper())
        } }
        subscribe()
        retry = { manager.removeUpdates(listener); subscribe() }
        awaitClose { manager.removeUpdates(listener) }
    }
}
