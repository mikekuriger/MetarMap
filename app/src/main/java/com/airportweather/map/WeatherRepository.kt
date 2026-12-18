package com.airportweather.map

import android.util.Log
import com.airportweather.map.utils.loadMetarDataFromCache
import com.airportweather.map.utils.loadTafDataFromCache
import com.airportweather.map.utils.saveMetarDataToCache
import com.airportweather.map.utils.saveTafDataToCache
import com.opencsv.CSVReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URL
import java.util.zip.GZIPInputStream

data class WeatherSnapshot(val metars: List<METAR>, val tafs: List<TAF>) {
    companion object {
        val EMPTY = WeatherSnapshot(emptyList(), emptyList())
    }
}

/**
 * Owns METAR + TAF download, parse, merge, and cache. Exposes the latest known data
 * via a single [snapshot] StateFlow so subscribers see one emission per refresh
 * (avoids the "flicker" of two rapid emissions when both lists update together).
 *
 * Both [loadCached] and [refresh] are safe to call from any coroutine; they marshal
 * their work to the IO dispatcher.
 */
class WeatherRepository(private val filesDir: File) {

    private companion object {
        /** METARs older than this are removed from the map instead of shown stale. */
        const val MAX_METAR_AGE_MINUTES = 180
    }

    private val _snapshot = MutableStateFlow(WeatherSnapshot.EMPTY)
    val snapshot: StateFlow<WeatherSnapshot> = _snapshot.asStateFlow()

    val metars: List<METAR> get() = _snapshot.value.metars
    val tafs: List<TAF> get() = _snapshot.value.tafs

    suspend fun loadCached() = withContext(Dispatchers.IO) {
        _snapshot.value = WeatherSnapshot(
            metars = dropStaleMetars(loadMetarDataFromCache(filesDir)),
            tafs = loadTafDataFromCache(filesDir),
        )
    }

    /**
     * Downloads fresh METAR + TAF data, merges with whatever is already in state
     * (or cache, if state is empty), saves the merged result back to disk, and
     * publishes both lists in a single atomic snapshot update.
     */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val current = _snapshot.value
        val baseMetars = current.metars.ifEmpty { loadMetarDataFromCache(filesDir) }
        val baseTafs = current.tafs.ifEmpty { loadTafDataFromCache(filesDir) }

        val freshMetars = downloadMetars()
        val freshTafs = downloadTafs()

        // Merge so stations that report less often than the feed's window don't
        // blink out between refreshes, then drop anything too old to trust --
        // otherwise a station that stops reporting keeps its last flight-category
        // colour on the map forever.
        val mergedMetars = dropStaleMetars(merge(baseMetars, freshMetars) { it.stationId })
        // The TAF download is the complete current set, so it replaces the old
        // one outright; the cache is only kept when the download failed.
        val mergedTafs = freshTafs.ifEmpty { baseTafs }

        saveMetarDataToCache(mergedMetars, filesDir)
        saveTafDataToCache(mergedTafs, filesDir)

        _snapshot.value = WeatherSnapshot(mergedMetars, mergedTafs)
    }

    private fun downloadMetars(): List<METAR> {
        return try {
            val url = URL(Endpoints.METAR_CSV_GZ)
            val connection = url.openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 60_000
            }
            val inputStream: InputStream = GZIPInputStream(connection.getInputStream())
            val outputFile = File(filesDir, "metars.cache.csv")
            FileOutputStream(outputFile).use { outputStream ->
                inputStream.copyTo(outputStream)
            }
            if (!outputFile.exists() || outputFile.length() == 0L) {
                throw Exception("Downloaded METAR file is empty or missing")
            }
            Log.d("METAR_DOWNLOAD", "Downloaded ${outputFile.length()} bytes")
            parseMetarCsv(outputFile)
        } catch (e: Exception) {
            Log.e("METAR_DOWNLOAD", "Error downloading METAR data: ${e.message}", e)
            emptyList()
        }
    }

    private fun downloadTafs(): List<TAF> {
        // The legacy bulk endpoint (tafs.cache.csv.gz) was retired by aviationweather.gov.
        // The replacement JSON API requires a bounding box; use CONUS coverage which
        // returns ~380 stations (~750 KB). International coverage would need extra
        // bbox calls — out of scope for now since this app is US-focused.
        return try {
            val url = URL(Endpoints.tafJson())
            val connection = url.openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 60_000
            }
            val body = connection.getInputStream().bufferedReader().use { it.readText() }
            if (body.isBlank()) {
                throw Exception("TAF JSON response is empty")
            }
            Log.d("TAF_DOWNLOAD", "Downloaded ${body.length} bytes")
            parseTafJson(body)
        } catch (e: Exception) {
            Log.e("TAF_DOWNLOAD", "Error downloading TAF data: ${e.message}", e)
            emptyList()
        }
    }

    private fun parseTafJson(body: String): List<TAF> {
        val out = mutableListOf<TAF>()
        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            Log.e("TAF_PARSE", "TAF response is not a JSON array", e)
            return out
        }

        for (i in 0 until array.length()) {
            try {
                val station = array.getJSONObject(i)
                parseTafStation(station)?.let { out += it }
            } catch (e: Exception) {
                Log.w("TAF_PARSE", "Skipping malformed station at $i", e)
            }
        }
        return out
    }

    private fun parseTafStation(json: JSONObject): TAF? {
        val stationId = json.optString("icaoId").takeIf { it.isNotBlank() } ?: return null
        val fcsts = json.optJSONArray("fcsts") ?: return null
        if (fcsts.length() == 0) return null

        // Pick the forecast period that covers "now"; fall back to the first period.
        // timeFrom/timeTo are unix seconds.
        val nowSec = System.currentTimeMillis() / 1000L
        val activeIndex = (0 until fcsts.length()).firstOrNull { idx ->
            val period = fcsts.getJSONObject(idx)
            val from = period.optLong("timeFrom", -1L)
            val to = period.optLong("timeTo", -1L)
            from in 0..nowSec && nowSec <= to
        } ?: 0

        val period = fcsts.getJSONObject(activeIndex)

        // visib can be a string ("6+", "VRB") or a number (3); normalize to String?
        val visibility = period.opt("visib")
            ?.toString()
            ?.takeIf { it.isNotBlank() && it != "null" }

        val cloudsArray = period.optJSONArray("clouds")
        val skyCover = mutableListOf<String?>()
        val cloudBase = mutableListOf<Int?>()
        if (cloudsArray != null) {
            for (j in 0 until minOf(3, cloudsArray.length())) {
                val cloud = cloudsArray.getJSONObject(j)
                val cover = cloud.opt("cover")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                val base = cloud.opt("base")?.toString()?.toIntOrNull()
                skyCover += cover
                cloudBase += base
            }
        }
        while (skyCover.size < 3) skyCover += null
        while (cloudBase.size < 3) cloudBase += null

        val taf = TAF(
            stationId = stationId,
            visibility = visibility,
            skyCover = skyCover,
            cloudBase = cloudBase,
        )
        taf.flightCategory = determineTafConditions(taf)
        return taf
    }

    // RFC-4180 CSV parsing via opencsv: handles commas inside quoted raw_text
    // (METAR remarks like "CB N,W TEMPO ..." used to silently drop those rows
    // because line.split(",") shifted every subsequent column).
    private fun parseMetarCsv(file: File): List<METAR> {
        val out = mutableListOf<METAR>()
        file.bufferedReader().use { reader ->
            CSVReader(reader).use { csv ->
                csv.readNext() // discard header row
                while (true) {
                    val fields = try {
                        csv.readNext() ?: break
                    } catch (e: Exception) {
                        Log.w("METAR_PARSE", "CSV read error, stopping", e)
                        break
                    }
                    parseMetarRow(fields)?.let { out += it }
                }
            }
        }
        return out
    }

    private fun parseMetarRow(fields: Array<String>): METAR? {
        // Need 44 columns to safely access fields[43] (elevation_m). Was < 43,
        // which let rows with exactly 43 fields throw IndexOutOfBoundsException
        // and get silently dropped by the catch below.
        if (fields.size < 44) {
            Log.w("METAR_PARSE", "Skipping row, only ${fields.size} fields")
            return null
        }
        // A METAR with no coordinates can't be plotted; skip silently instead of
        // throwing through the catch and logging at WARN every refresh.
        val lat = fields[3].toDoubleOrNull() ?: return null
        val lon = fields[4].toDoubleOrNull() ?: return null

        return try {
            METAR(
                stationId = fields[1],
                observationTime = fields[2],
                latitude = lat,
                longitude = lon,
                tempC = fields[5].toDoubleOrNull(),
                dewpointC = fields[6].toDoubleOrNull(),
                windDirDegrees = fields[7].toIntOrNull(),
                windSpeedKt = fields[8].toIntOrNull(),
                windGustKt = fields[9].toIntOrNull(),
                visibility = fields[10],
                altimeterInHg = fields[11].toDoubleOrNull(),
                wxString = fields[21],
                skyCover1 = fields.getOrNull(22),
                cloudBase1 = fields.getOrNull(23)?.toIntOrNull(),
                skyCover2 = fields.getOrNull(24),
                cloudBase2 = fields.getOrNull(25)?.toIntOrNull(),
                skyCover3 = fields.getOrNull(26),
                cloudBase3 = fields.getOrNull(27)?.toIntOrNull(),
                skyCover4 = fields.getOrNull(28),
                cloudBase4 = fields.getOrNull(29)?.toIntOrNull(),
                flightCategory = fields[30],
                metarType = fields[42],
                elevationM = fields[43].toIntOrNull()
            )
        } catch (e: Exception) {
            Log.w("METAR_PARSE", "Failed to parse row for ${fields.getOrNull(1)}", e)
            null
        }
    }

    internal fun determineTafConditions(forecast: TAF): String {
        val ceilingFt = forecast.skyCover.zip(forecast.cloudBase)
            .mapNotNull { (cover, base) ->
                base?.takeIf { cover?.uppercase() in setOf("BKN", "OVC", "VV") }
            }
            .minOrNull()

        val visibilityMiles = forecast.visibility
            ?.trim()
            ?.removeSuffix("+")
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }

        val categories = listOfNotNull(
            ceilingFt?.let { feet ->
                when {
                    feet > 3000 -> "VFR"
                    feet >= 1000 -> "MVFR"
                    feet >= 500 -> "IFR"
                    else -> "LIFR"
                }
            },
            visibilityMiles?.let { miles ->
                when {
                    miles > 5.0 -> "VFR"
                    miles >= 3.0 -> "MVFR"
                    miles >= 1.0 -> "IFR"
                    else -> "LIFR"
                }
            },
        )

        val severity = mapOf("VFR" to 0, "MVFR" to 1, "IFR" to 2, "LIFR" to 3)
        return categories.maxByOrNull { severity.getValue(it) } ?: "Unknown"
    }

    /**
     * Removes METARs observed more than [MAX_METAR_AGE_MINUTES] ago. Rows whose
     * timestamp can't be parsed are kept (the popup shows "age unknown").
     */
    private fun dropStaleMetars(metars: List<METAR>): List<METAR> =
        metars.filter { metar ->
            val age = calculateMetarAge(metar.observationTime)
            age == null || age <= MAX_METAR_AGE_MINUTES
        }

    private inline fun <T> merge(cached: List<T>, fresh: List<T>, keyOf: (T) -> String): List<T> {
        if (fresh.isEmpty()) return cached
        val map = cached.associateBy(keyOf).toMutableMap()
        fresh.forEach { map[keyOf(it)] = it }
        return map.values.toList()
    }
}
