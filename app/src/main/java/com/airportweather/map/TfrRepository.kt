package com.airportweather.map

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Owns TFR GeoJSON download, parse, and cache. Always tries to fetch fresh
 * data on [refresh] — TFRs change frequently and a stale cache is worse
 * than no data. The cache is only used as a fallback when the network
 * request fails (e.g. the user has no connection).
 */
class TfrRepository(
    private val filesDir: File,
    private val sourceUrl: String = Endpoints.TFR_GEOJSON,
) {

    private val _tfrs = MutableStateFlow<List<TFRFeature>>(emptyList())
    val tfrs: StateFlow<List<TFRFeature>> = _tfrs.asStateFlow()

    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        val parsed = downloadOrFallback() ?: return@withContext false
        _tfrs.value = parsed
        true
    }

    /**
     * Try the network; on any failure, use the cached file if one exists.
     * Returns null only when both network and cache are unavailable or invalid.
     */
    private suspend fun downloadOrFallback(): List<TFRFeature>? {
        val cacheDir = File(filesDir, "geojson").apply { mkdirs() }
        val tfrFile = File(cacheDir, "tfrs.geojson")

        return try {
            Log.d("TFR", "Downloading fresh TFR GeoJSON")
            download(cacheDir)
        } catch (e: IOException) {
            Log.w("TFR", "Failed to download TFR GeoJSON: ${e.message}")
            readCached(tfrFile)
        }
    }

    private fun readCached(file: File): List<TFRFeature>? {
        if (!file.exists() || file.length() == 0L) {
            Log.w("TFR", "No cached TFR GeoJSON available")
            return null
        }

        return try {
            Log.d("TFR", "Falling back to cached version (${file.length()} bytes)")
            parseGeoJson(file)
        } catch (e: IOException) {
            Log.w("TFR", "Cached TFR GeoJSON is invalid: ${e.message}")
            null
        }
    }

    private suspend fun download(targetDir: File): List<TFRFeature> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        var temporaryFile: File? = null
        try {
            val activeConnection = (URL(sourceUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            connection = activeConnection
            activeConnection.connect()

            if (activeConnection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP error: ${activeConnection.responseCode}")
            }

            val outputFile = File(targetDir, "tfrs.geojson")
            val downloadFile = File.createTempFile("tfrs-", ".tmp", targetDir)
            temporaryFile = downloadFile
            activeConnection.inputStream.use { inputStream: InputStream ->
                FileOutputStream(downloadFile).use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }

            val parsed = parseGeoJson(downloadFile)
            if (!downloadFile.renameTo(outputFile)) {
                throw IOException("Unable to replace cached TFR GeoJSON")
            }
            Log.d("TFR", "Downloaded ${outputFile.length()} bytes")
            parsed
        } catch (e: Exception) {
            throw IOException("Error downloading TFR GeoJSON: ${e.message}", e)
        } finally {
            temporaryFile?.delete()
            connection?.disconnect()
        }
    }

    private fun parseGeoJson(file: File): List<TFRFeature> {
        val geoJsonString = try {
            file.bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            throw IOException("Unable to read TFR GeoJSON: ${e.message}", e)
        }
        val root = try {
            JSONObject(geoJsonString)
        } catch (e: Exception) {
            throw IOException("Invalid TFR GeoJSON: ${e.message}", e)
        }
        if (root.optString("type") != "FeatureCollection") {
            throw IOException("Invalid TFR GeoJSON: expected a FeatureCollection")
        }
        val featuresArray = root.optJSONArray("features")
            ?: throw IOException("Invalid TFR GeoJSON: missing features array")

        val features = mutableListOf<TFRFeature>()
        for (i in 0 until featuresArray.length()) {
            try {
                val feature = featuresArray.getJSONObject(i)
                val geometry = feature.getJSONObject("geometry")
                val properties = feature.getJSONObject("properties")
                val type = geometry.getString("type")
                if (type != "Polygon") continue

                val coordinatesJson = geometry.getJSONArray("coordinates")
                val parsedCoordinates = mutableListOf<List<List<Double>>>()
                for (j in 0 until coordinatesJson.length()) {
                    val ring = coordinatesJson.getJSONArray(j)
                    val parsedRing = mutableListOf<List<Double>>()
                    for (k in 0 until ring.length()) {
                        val point = ring.getJSONArray(k)
                        parsedRing.add(listOf(point.getDouble(0), point.getDouble(1)))
                    }
                    parsedCoordinates.add(parsedRing)
                }

                val geometryObj = TFRGeometry(type, parsedCoordinates)
                val tfrProperties = TFRProperties(
                    description = properties.optString("description", "No description available"),
                    notam = properties.optString("notam", "Unknown"),
                    dateIssued = properties.optString("dateIssued", "Unknown"),
                    dateEffective = properties.optString("dateEffective", "Unknown"),
                    dateExpire = properties.optString("dateExpire", "Ongoing"),
                    type = properties.optString("type", "Unknown"),
                    altitudeMin = properties.optString("lowerVal", "Surface"),
                    altitudeMax = properties.optString("upperVal", "Unlimited"),
                    facility = properties.optString("facility", "Unknown"),
                )
                features.add(TFRFeature(tfrProperties, geometryObj))
            } catch (e: Exception) {
                Log.w("TFR", "Skipping malformed TFR feature at index $i: ${e.message}")
            }
        }
        return features
    }
}
