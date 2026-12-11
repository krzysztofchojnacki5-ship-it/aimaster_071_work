package pl.aimasterpro.app.core

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Real, keyless hourly forecast adapter backed by Open-Meteo.
 * It is deliberately narrow: it executes weather requests only and never fabricates fallback data.
 */
object WeatherForecastToolEngine {
    enum class Status { SUCCESS, LOCATION_REQUIRED, FAILED }

    data class Outcome(val status: Status, val message: String)

    private data class Place(val name: String, val country: String, val latitude: Double, val longitude: Double)

    private val weatherSignal = Regex("(?iu)\\b(pogod\\w*|temperatur\\w*|opad\\w*|deszcz\\w*|wiatr\\w*|prognoz\\w*|weather|forecast)\\b")
    private val timeRangePattern = Regex("(?iu)(?:mi[eę]dzy\\s+|od\\s*)?(\\d{1,2})(?::(\\d{2}))?\\s*(?:-|–|—|do|a)\\s*(\\d{1,2})(?::(\\d{2}))?")
    private val locationPattern = Regex("(?iu)\\b(?:w|dla|okolice|okolica)\\s+([\\p{L}][\\p{L}\\p{M}'’.-]*(?:\\s+[\\p{L}][\\p{L}\\p{M}'’.-]*){0,2})")
    private val capitalizedPlacePattern = Regex("(?u)(?:pogod\\w*|temperatur\\w*|prognoz\\w*)\\s+(?:dla\\s+)?([A-ZĄĆĘŁŃÓŚŹŻ][\\p{L}\\p{M}'’.-]*(?:\\s+[A-ZĄĆĘŁŃÓŚŹŻ][\\p{L}\\p{M}'’.-]*){0,2})")
    private val nonPlaceWords = setOf(
        "godzinach", "godzinie", "godziny", "między", "miedzy", "jutro", "dzisiaj",
        "dziś", "dzis", "teraz", "rano", "wieczorem", "nocy", "dniu", "przedziale",
        "zakresie", "okresie", "weekend", "tygodniu"
    )

    fun isWeatherRequest(prompt: String): Boolean = prompt.isNotBlank() && weatherSignal.containsMatchIn(prompt)

    internal fun extractLocation(prompt: String): String? {
        val candidates = locationPattern.findAll(prompt).mapNotNull { it.groupValues.getOrNull(1) }.toList() +
            listOfNotNull(capitalizedPlacePattern.find(prompt)?.groupValues?.getOrNull(1))
        return candidates.asSequence().map { raw ->
            raw.trim().split(Regex("(?iu)\\s+(?:od|mi[eę]dzy|miedzy|na|jutro|dzisiaj|dziś|w godzinach|o godzinie)\\b"))
                .firstOrNull().orEmpty().trim().trim(',', '.', ';', ':')
        }.firstOrNull { candidate ->
            candidate.isNotBlank() && candidate.lowercase(Locale.ROOT) !in nonPlaceWords &&
                candidate.length in 2..60 && candidate.any(Char::isLetter)
        }
    }

    internal fun parseHourRange(prompt: String): Pair<Int, Int>? {
        val match = timeRangePattern.find(prompt) ?: return null
        val start = match.groupValues[1].toIntOrNull() ?: return null
        val startMinute = match.groupValues[2].ifBlank { "0" }.toIntOrNull() ?: return null
        val end = match.groupValues[3].toIntOrNull() ?: return null
        val endMinute = match.groupValues[4].ifBlank { "0" }.toIntOrNull() ?: return null
        if (start !in 0..23 || end !in 0..24 || startMinute !in 0..59 || endMinute !in 0..59) return null
        if (start == end && startMinute == endMinute) return null
        return start to end
    }

    fun execute(prompt: String, now: LocalDateTime = LocalDateTime.now()): Outcome {
        if (!isWeatherRequest(prompt)) return Outcome(Status.FAILED, "To zapytanie nie dotyczy pogody.")
        val city = extractLocation(prompt)
            ?: return Outcome(Status.LOCATION_REQUIRED, "Podaj miejscowość, dla której mam pobrać prognozę. Nie potrzebuję klucza API ani dostępu do Twojej lokalizacji — wystarczy nazwa miasta lub miejscowości.")
        return try {
            val place = geocode(city)
                ?: return Outcome(Status.FAILED, "Nie znalazłem miejscowości „$city” w usłudze geokodowania Open-Meteo. Sprawdź pisownię lub podaj pobliskie większe miasto.")
            val forecast = fetchForecast(place)
            val times = forecast.getJSONObject("hourly").getJSONArray("time")
            val hourly = forecast.getJSONObject("hourly")
            val range = parseHourRange(prompt)
            val tomorrowOnly = Regex("(?iu)\\bjutro\\b").containsMatchIn(prompt)
            val todayOnly = Regex("(?iu)\\b(?:dzisiaj|dziś|dzis)\\b").containsMatchIn(prompt)
            val selectedIndices = if (range == null) {
                (0 until times.length()).asSequence().filter { index ->
                    val dateTime = runCatching { LocalDateTime.parse(times.getString(index)) }.getOrNull() ?: return@filter false
                    !dateTime.isBefore(now.minusMinutes(1)) &&
                        (!tomorrowOnly || dateTime.toLocalDate().isAfter(now.toLocalDate())) &&
                        (!todayOnly || dateTime.toLocalDate() == now.toLocalDate())
                }.take(6).toList()
            } else {
                val (startHour, endHour) = range
                val startIndex = (0 until times.length()).asSequence().firstOrNull { index ->
                    val dateTime = runCatching { LocalDateTime.parse(times.getString(index)) }.getOrNull() ?: return@firstOrNull false
                    dateTime.hour == startHour && dateTime.minute == 0 && !dateTime.isBefore(now) &&
                        (!tomorrowOnly || dateTime.toLocalDate().isAfter(now.toLocalDate())) &&
                        (!todayOnly || dateTime.toLocalDate() == now.toLocalDate())
                } ?: return Outcome(Status.FAILED, "Nie ma dostępnej prognozy dla wskazanego przedziału i daty w najbliższych dniach.")
                val start = LocalDateTime.parse(times.getString(startIndex))
                val endDate = if (endHour > startHour) start.toLocalDate() else start.toLocalDate().plusDays(1)
                val end = if (endHour == 24) endDate.plusDays(1).atStartOfDay() else endDate.atTime(endHour, 0)
                (0 until times.length()).asSequence().filter { index ->
                    val dateTime = runCatching { LocalDateTime.parse(times.getString(index)) }.getOrNull() ?: return@filter false
                    !dateTime.isBefore(start) && dateTime.isBefore(end)
                }.toList()
            }
            if (selectedIndices.isEmpty()) return Outcome(Status.FAILED, "Usługa pogodowa nie zwróciła godzin dla wybranego przedziału.")
            val location = buildString {
                append(place.name)
                if (place.country.isNotBlank()) append(", ").append(place.country)
            }
            val lines = selectedIndices.map { index ->
                val time = LocalDateTime.parse(times.getString(index))
                val temperature = hourly.optJSONArray("temperature_2m")?.optDouble(index)
                val precipitationProbability = hourly.optJSONArray("precipitation_probability")?.optInt(index)
                val precipitation = hourly.optJSONArray("precipitation")?.optDouble(index)
                val wind = hourly.optJSONArray("wind_speed_10m")?.optDouble(index)
                val code = hourly.optJSONArray("weather_code")?.optInt(index) ?: -1
                buildString {
                    append("• ").append(time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                    append(" — ").append(weatherDescription(code))
                    if (temperature != null && temperature.isFinite()) append(", ").append(String.format(Locale.ROOT, "%.1f°C", temperature))
                    if (precipitationProbability != null && precipitationProbability >= 0) append(", prawdopodobieństwo opadów ").append(precipitationProbability).append("%")
                    if (precipitation != null && precipitation.isFinite()) append(", opad ").append(String.format(Locale.ROOT, "%.1f mm", precipitation))
                    if (wind != null && wind.isFinite()) append(", wiatr ").append(String.format(Locale.ROOT, "%.1f km/h", wind))
                }
            }
            val interval = range?.let { "Przedział: ${it.first}:00–${it.second}:00." } ?: "Najbliższe 6 godzin."
            Outcome(
                Status.SUCCESS,
                "🌦️ Prognoza godzinowa dla $location\n$interval\n\n${lines.joinToString("\n")}\n\nŹródło: Open-Meteo (geokodowanie i prognoza godzinowa). Dane pobrane bezpośrednio z API; prognoza może się zmieniać. https://open-meteo.com/"
            )
        } catch (error: Exception) {
            val reason = when (error) {
                is java.net.SocketTimeoutException -> "przekroczono limit czasu połączenia"
                is java.io.IOException -> "problem z połączeniem sieciowym"
                else -> "nie udało się odczytać poprawnej odpowiedzi usługi"
            }
            Outcome(Status.FAILED, "Nie udało się pobrać rzeczywistej prognozy z Open-Meteo: $reason. Nie zastępuję jej zgadywaną prognozą. Spróbuj ponownie za chwilę.")
        }
    }

    private fun geocode(city: String): Place? {
        val query = URLEncoder.encode(city, "UTF-8")
        val json = requestJson("https://geocoding-api.open-meteo.com/v1/search?name=$query&count=1&language=pl&format=json")
        val results = json.optJSONArray("results") ?: return null
        if (results.length() == 0) return null
        val first = results.getJSONObject(0)
        val latitude = first.optDouble("latitude", Double.NaN)
        val longitude = first.optDouble("longitude", Double.NaN)
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        return Place(first.optString("name", city), first.optString("country", ""), latitude, longitude)
    }

    private fun fetchForecast(place: Place): JSONObject {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${place.latitude}&longitude=${place.longitude}" +
            "&hourly=temperature_2m,precipitation_probability,precipitation,wind_speed_10m,weather_code" +
            "&forecast_days=7&timezone=auto"
        return requestJson(url)
    }

    private fun requestJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json")
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val output = StringBuilder()
                val buffer = CharArray(8_192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (output.length + count > 1_000_000) throw java.io.IOException("Odpowiedź API przekracza limit rozmiaru.")
                    output.append(buffer, 0, count)
                }
                output.toString()
            }.orEmpty()
            if (code !in 200..299) throw java.io.IOException("Open-Meteo HTTP $code")
            if (body.isBlank()) throw java.io.IOException("Pusta odpowiedź Open-Meteo")
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun weatherDescription(code: Int): String = when (code) {
        0 -> "bezchmurnie"
        1 -> "przeważnie słonecznie"
        2 -> "częściowe zachmurzenie"
        3 -> "pochmurno"
        45, 48 -> "mgła"
        51, 53, 55 -> "mżawka"
        56, 57 -> "marznąca mżawka"
        61, 63, 65 -> "deszcz"
        66, 67 -> "marznący deszcz"
        71, 73, 75 -> "opady śniegu"
        77 -> "ziarna śniegu"
        80, 81, 82 -> "przelotne opady deszczu"
        85, 86 -> "przelotne opady śniegu"
        95 -> "burza"
        96, 99 -> "burza z gradem"
        else -> "warunki nieokreślone (kod $code)"
    }
}
