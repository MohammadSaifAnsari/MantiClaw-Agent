package com.manticlaw.app.data.search

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Open-Meteo Weather client for Manticlaw.
 *
 * Provides real-time weather and forecasts worldwide without requiring an API key.
 */
@Singleton
class OpenMeteoClient @Inject constructor(
    private val http: OkHttpClient,
    private val json: Json,
) {
    companion object {
        private const val TAG = "OpenMeteoClient"
        private const val GEOCODING_URL = "https://geocoding-api.open-meteo.com/v1/search?name=%s&count=1&language=en&format=json"
        private const val FORECAST_URL = "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto"
    }

    data class WeatherReport(
        val locationName: String,
        val country: String,
        val currentTemp: Double,
        val feelsLike: Double,
        val humidity: Int,
        val windSpeed: Double,
        val condition: String,
        val dailyForecast: List<DayForecast>,
    )

    data class DayForecast(
        val date: String,
        val minTemp: Double,
        val maxTemp: Double,
        val condition: String,
        val rainProbability: Int,
    )

    data class WeatherResult(
        val report: WeatherReport? = null,
        val error: String? = null,
    )

    suspend fun getWeather(location: String): WeatherResult = withContext(Dispatchers.IO) {
        val cleanLoc = location.trim()
        if (cleanLoc.isBlank()) {
            return@withContext WeatherResult(error = "Location query cannot be empty.")
        }

        val client = http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            // 1. Geocode location name
            val geoUrl = String.format(
                java.util.Locale.US,
                GEOCODING_URL,
                URLEncoder.encode(cleanLoc, StandardCharsets.UTF_8.name())
            )
            val geoReq = Request.Builder()
                .url(geoUrl)
                .header("User-Agent", "Manticlaw/1.1.0 (Android; Weather Assistant)")
                .build()

            var lat = 0.0
            var lon = 0.0
            var resolvedName = cleanLoc
            var country = ""

            client.newCall(geoReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext WeatherResult(error = "Geocoding failed with HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject
                val results = root["results"]?.jsonArray
                if (results == null || results.isEmpty()) {
                    return@withContext WeatherResult(error = "Location '$cleanLoc' not found.")
                }

                val first = results[0].jsonObject
                lat = (first["latitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()) ?: 0.0
                lon = (first["longitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()) ?: 0.0
                resolvedName = first["name"]?.jsonPrimitive?.contentOrNull ?: cleanLoc
                country = first["country"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }

            // 2. Fetch forecast
            val forecastUrl = String.format(java.util.Locale.US, FORECAST_URL, lat, lon)
            val forecastReq = Request.Builder()
                .url(forecastUrl)
                .header("User-Agent", "Manticlaw/1.1.0 (Android; Weather Assistant)")
                .build()

            client.newCall(forecastReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext WeatherResult(error = "Forecast failed with HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject

                val currentObj = root["current"]?.jsonObject
                    ?: return@withContext WeatherResult(error = "Missing current weather data.")

                val temp = currentObj["temperature_2m"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                val feelsLike = currentObj["apparent_temperature"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: temp
                val humidity = currentObj["relative_humidity_2m"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                val wind = currentObj["wind_speed_10m"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                val code = currentObj["weather_code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                val condition = describeWmoCode(code)

                val dailyList = mutableListOf<DayForecast>()
                val dailyObj = root["daily"]?.jsonObject
                if (dailyObj != null) {
                    val dates = dailyObj["time"]?.jsonArray?.map { it.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
                    val maxTemps = dailyObj["temperature_2m_max"]?.jsonArray?.map {
                        it.jsonPrimitive.contentOrNull?.toDoubleOrNull() ?: 0.0
                    }.orEmpty()
                    val minTemps = dailyObj["temperature_2m_min"]?.jsonArray?.map {
                        it.jsonPrimitive.contentOrNull?.toDoubleOrNull() ?: 0.0
                    }.orEmpty()
                    val codes = dailyObj["weather_code"]?.jsonArray?.map { it.jsonPrimitive.contentOrNull?.toIntOrNull() ?: 0 }.orEmpty()
                    val rainProbs = dailyObj["precipitation_probability_max"]?.jsonArray?.map {
                        it.jsonPrimitive.contentOrNull?.toIntOrNull() ?: 0
                    }.orEmpty()

                    for (i in 0 until minOf(dates.size, 3)) {
                        dailyList.add(
                            DayForecast(
                                date = dates.getOrElse(i) { "" },
                                minTemp = minTemps.getOrElse(i) { 0.0 },
                                maxTemp = maxTemps.getOrElse(i) { 0.0 },
                                condition = describeWmoCode(codes.getOrElse(i) { 0 }),
                                rainProbability = rainProbs.getOrElse(i) { 0 },
                            )
                        )
                    }
                }

                val report = WeatherReport(
                    locationName = resolvedName,
                    country = country,
                    currentTemp = temp,
                    feelsLike = feelsLike,
                    humidity = humidity,
                    windSpeed = wind,
                    condition = condition,
                    dailyForecast = dailyList,
                )

                WeatherResult(report = report)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get weather for '$location': ${e.message}")
            WeatherResult(error = "Weather lookup error: ${e.message}")
        }
    }

    fun describeWmoCode(code: Int): String = when (code) {
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Foggy"
        51, 53, 55 -> "Drizzle"
        56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Rain"
        66, 67 -> "Freezing rain"
        71, 73, 75 -> "Snow fall"
        77 -> "Snow grains"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95 -> "Thunderstorm"
        96, 99 -> "Thunderstorm with hail"
        else -> "Cloudy"
    }
}
