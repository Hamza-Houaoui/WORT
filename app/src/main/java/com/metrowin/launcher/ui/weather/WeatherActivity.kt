package com.metrowin.launcher.ui.weather

import android.annotation.SuppressLint
import android.location.LocationManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.metrowin.launcher.R
import com.metrowin.launcher.data.PlaceMatch
import com.metrowin.launcher.data.SavedCity
import com.metrowin.launcher.data.SettingsStore
import com.metrowin.launcher.data.WeatherData
import com.metrowin.launcher.data.WeatherRepository
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.mini.MiniActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Standalone Forecast activity so Forecast is directly launchable from any Android launcher. */
class WeatherActivity : MiniActivity() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val store = remember { SettingsStore.of(context) }
        val repo = remember { WeatherRepository(context) }

        var settings by remember { mutableStateOf(store.load()) }
        var weather by remember { mutableStateOf(repo.cached()) }
        var others by remember { mutableStateOf<List<Pair<SavedCity, WeatherData?>>>(emptyList()) }

        fun refresh(force: Boolean = false) {
            val s = settings
            if (s.weatherLatitude.isNaN() || s.weatherLongitude.isNaN()) return
            scope.launch {
                val fetched = withContext(Dispatchers.IO) {
                    val w = repo.fetch(s.weatherLatitude, s.weatherLongitude, s.weatherFahrenheit)
                    val air = repo.fetchAir(s.weatherLatitude, s.weatherLongitude)
                    w?.copy(air = air)
                }
                if (fetched != null) {
                    weather = fetched
                    repo.save(fetched)
                } else if (force) {
                    MetroToast.show(context, "Weather unavailable")
                }
            }
        }

        fun refreshCities() {
            val list = settings.weatherCities
            if (list.isEmpty()) {
                others = emptyList()
                return
            }
            scope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    list.map { c -> c to repo.fetch(c.latitude, c.longitude, settings.weatherFahrenheit) }
                }
                others = loaded
            }
        }

        LaunchedEffect(Unit) {
            refresh(force = false)
            refreshCities()
        }

        WeatherScreen(
            weather = weather,
            place = settings.weatherCity,
            others = others,
            blocks = settings.weatherBlocks,
            fahrenheit = settings.weatherFahrenheit,
            onFahrenheit = { f ->
                settings = settings.copy(weatherFahrenheit = f).also { store.save(it) }
                refresh(force = true)
            },
            onSearch = { q -> withContext(Dispatchers.IO) { repo.search(q, Locale.getDefault().language) } },
            onChoosePlace = { p ->
                settings = settings.copy(weatherCity = p.displayName, weatherLatitude = p.latitude, weatherLongitude = p.longitude).also { store.save(it) }
                refresh(force = true)
            },
            onFollow = { p: PlaceMatch ->
                val city = SavedCity(p.displayName, p.latitude, p.longitude)
                if (settings.weatherCities.none { it.key == city.key }) {
                    settings = settings.copy(weatherCities = settings.weatherCities + city).also { store.save(it) }
                    refreshCities()
                }
            },
            onUnfollow = { c ->
                settings = settings.copy(weatherCities = settings.weatherCities.filterNot { it.key == c.key }).also { store.save(it) }
                refreshCities()
            },
            onUseLocation = {
                @SuppressLint("MissingPermission")
                val here = runCatching {
                    val lm = context.getSystemService(LocationManager::class.java)
                    listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                        .maxByOrNull { it.time }
                }.getOrNull()
                if (here == null) {
                    MetroToast.show(context, R.string.weather_no_location)
                } else {
                    settings = settings.copy(
                        weatherCity = context.getString(R.string.weather_my_location),
                        weatherLatitude = here.latitude,
                        weatherLongitude = here.longitude,
                    ).also { store.save(it) }
                    refresh(force = true)
                }
            },
            onRefresh = { refresh(force = true); refreshCities() },
            onChooseCity = { },
        )
    }
}
