package com.safrota.app

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable data class SavedStop(val id: String, val name: String, val city: String, val lat: Double, val lon: Double, val mode: String = "bus")
@Serializable data class SavedLine(val line: LineBrief, val city: String)

@Serializable data class Visit(val place: Place, val count: Int = 1)

@Serializable data class Saved(
    val city: String? = null,
    val stops: List<SavedStop> = emptyList(),
    val lines: List<SavedLine> = emptyList(),
    val home: Place? = null,
    val work: Place? = null,
    val recents: List<Place> = emptyList(),
    val visits: List<Visit> = emptyList(),
    val voice: Boolean = true,
    val voiceHeadphonesOnly: Boolean = true,
    val mapLook: String = "auto",
)

/** Yalnız telefonda duran kişisel seçimler; hiçbir yere gönderilmez. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("safrota", Context.MODE_PRIVATE)
    fun read(): Saved = prefs.getString("saved", null)?.let { runCatching { AppJson.decodeFromString<Saved>(it) }.getOrNull() } ?: Saved()
    fun write(s: Saved) = prefs.edit().putString("saved", AppJson.encodeToString(s)).apply()
}
