package com.metrowin.launcher.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import java.net.URLEncoder

/** Fetches the weather and finds places on Open-Meteo (with OpenStreetMap Nominatim fallback), and keeps the last weather so the tile has something offline. */
class WeatherRepository(context: Context) {
    private val prefs = Prefs.main(context)

    /** The weather fetched last, or null if there never was one. */
    fun cached(): WeatherData? = prefs.getString(KEY_CACHE, null)?.let(OpenMeteo::decode)

    fun save(data: WeatherData?) = prefs.edit {
        if (data == null) remove(KEY_CACHE) else putString(KEY_CACHE, OpenMeteo.encode(data))
    }

    /** Blocking, call it off the main thread. Null when there is no connection or the answer is not a forecast. */
    fun fetch(latitude: Double, longitude: Double, fahrenheit: Boolean): WeatherData? =
        get(OpenMeteo.forecastUrl(latitude, longitude, fahrenheit))
            ?.let { OpenMeteo.parseForecast(it, fahrenheit, System.currentTimeMillis()) }

    /** Blocking. The air and the pollen of a place, or null when there is no connection or the model does not cover it. */
    fun fetchAir(latitude: Double, longitude: Double): AirQuality? = get(OpenMeteo.airUrl(latitude, longitude))?.let(OpenMeteo::parseAir)

    /** Blocking. Null when the search could not be made, an empty list when nothing matches. */
    fun search(name: String, language: String): List<PlaceMatch>? {
        if (name.isBlank()) return emptyList()
        val primaryRaw = get(OpenMeteo.geocodingUrl(name, language))
        val primary = primaryRaw?.let(OpenMeteo::parsePlaces)
        if (primary != null && primary.size >= 3) return primary

        val encoded = URLEncoder.encode(name.trim(), "UTF-8")
        val nomUrl = "https://nominatim.openstreetmap.org/search?q=$encoded&format=jsonv2&addressdetails=1&limit=8&accept-language=$language"
        val nomRaw = get(nomUrl)
        val fallback = nomRaw?.let(::parseNominatim)
        if (primary == null && fallback == null) return null

        val merged = LinkedHashMap<String, PlaceMatch>()
        (primary.orEmpty() + fallback.orEmpty()).forEach { p ->
            val key = "${p.name.lowercase()}|${p.country.lowercase()}"
            if (key !in merged) merged[key] = p
        }
        return merged.values.toList()
    }

    private fun parseNominatim(json: String): List<PlaceMatch> = runCatching {
        val arr = JSONArray(json)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val lat = o.optString("lat").toDoubleOrNull() ?: continue
                val lon = o.optString("lon").toDoubleOrNull() ?: continue
                val addr = o.optJSONObject("address")
                val placeName = o.optString("name").ifBlank {
                    addr?.optString("city")
                        ?: addr?.optString("town")
                        ?: addr?.optString("village")
                        ?: o.optString("display_name").substringBefore(',')
                }.trim()
                if (placeName.isBlank()) continue
                val region = addr?.optString("state")?.ifBlank { addr.optString("county") }.orEmpty()
                val country = addr?.optString("country").orEmpty()
                add(PlaceMatch(name = placeName, region = region, country = country, latitude = lat, longitude = lon))
            }
        }
    }.getOrDefault(emptyList())

    /** Only the Open-Meteo and Nominatim hosts (see [SafeHttp]). */
    private fun get(address: String): String? = SafeHttp.get(address, HOSTS)

    private companion object {
        const val KEY_CACHE = "weather_cache"
        val HOSTS = setOf("api.open-meteo.com", "geocoding-api.open-meteo.com", "air-quality-api.open-meteo.com", "nominatim.openstreetmap.org")
    }
}
