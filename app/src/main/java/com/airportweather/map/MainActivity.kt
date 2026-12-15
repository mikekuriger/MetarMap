package com.airportweather.map

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import com.airportweather.map.databinding.ActivityMainBinding
import com.google.android.gms.location.*
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.OnMapReadyCallback
import com.google.android.gms.maps.SupportMapFragment
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.Circle
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.Dash
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polygon
import com.google.android.gms.maps.model.PolygonOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.maps.model.TileOverlay
import com.google.android.gms.maps.model.TileOverlayOptions
import com.google.android.material.navigation.NavigationView
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.text.*
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.TypedValue
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.WindowCompat
import com.airportweather.map.aircraft.AircraftRepository
import com.airportweather.map.aircraft.AircraftSelectionStore
import com.airportweather.map.utils.AirportDatabaseHelper
import com.airportweather.map.utils.buildFlightPlanFromText
import com.airportweather.map.utils.DatabaseSyncUtils
import com.airportweather.map.utils.FlightPlanHolder
import com.airportweather.map.utils.FlightPlanUtils
import com.airportweather.map.utils.Waypoint
import java.net.InetAddress
import androidx.core.graphics.createBitmap
import androidx.core.view.isVisible
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt

// Data classes moved to: WeatherModels.kt, TfrModels.kt, StratuxModels.kt, FlightData.kt
// METAR/TAF download + parse moved to: WeatherRepository.kt
// TFR download + parse moved to: TfrRepository.kt

// AviationWeather sometimes returns observation_time with milliseconds
// (2026-05-09T21:18:00.000Z) and sometimes without. Try both so the format
// can drift either way without breaking the popup.
private val METAR_TIME_PATTERNS = listOf(
    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
    "yyyy-MM-dd'T'HH:mm:ss'Z'",
)

// TFR GeoJSON dates currently arrive as "2026-05-08T20:05:29" (no zone, no millis),
// but the upstream is a third-party feed and could drift. Accept the common variants.
private val TFR_DATE_PATTERNS = listOf(
    "yyyy-MM-dd'T'HH:mm:ss",
    "yyyy-MM-dd'T'HH:mm:ss'Z'",
    "yyyy-MM-dd'T'HH:mm:ss.SSS",
    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
)

fun parseTfrDate(value: String?): Date? {
    if (value.isNullOrBlank() || value == "null") return null
    for (pattern in TFR_DATE_PATTERNS) {
        try {
            return SimpleDateFormat(pattern, Locale.US).parse(value)
        } catch (_: Exception) {
            // try next pattern
        }
    }
    Log.w("TFR_DATE", "Could not parse date='$value'")
    return null
}

fun calculateMetarAge(observationTime: String?): Int? {
    if (observationTime.isNullOrBlank()) return null
    val now = System.currentTimeMillis()
    for (pattern in METAR_TIME_PATTERNS) {
        try {
            val df = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val obs = df.parse(observationTime) ?: continue
            return ((now - obs.time) / 60_000L).toInt()
        } catch (_: Exception) {
            // try the next pattern
        }
    }
    Log.w("METAR_AGE", "Could not parse observation_time='$observationTime'")
    return null
}
fun getCurrentTimeLocalFormat(): String {
    val dateFormat = SimpleDateFormat("MMM dd, yyyy h:mm a", Locale.getDefault())
    dateFormat.timeZone = TimeZone.getDefault() // Use the device's default timezone
    return dateFormat.format(Date())
}
fun calculateDensityAltitude(elevation: Int?, tempC: Double?, altimeter: Double = 29.92, dewpointC: Double? = null): Int {
    if (elevation == null || tempC == null) return 0
    // Step 1: Calculate pressure altitude
    val pressureAlt = elevation + ((29.92 - altimeter) * 1000)
    // Step 2: Calculate standard temperature at elevation (ISA)
    val standardTemp = 15.0 - (elevation * 2.0 / 1000.0)
    // Step 3: Calculate temperature deviation
    val tempDeviation = tempC - standardTemp
    // Step 4: Calculate density altitude adjustment for temperature
    val tempAdjustment = (120 * tempDeviation)
    // Step 5: Humidity effect if dewpoint is provided. Moist air is LESS dense,
    // so humidity always raises density altitude. Model it as the virtual
    // temperature increase (Tv - T), fed through the same 120 ft/°C rule.
    val humidityAdjustment = if (dewpointC != null) {
        val vaporPressureHpa = 6.11 * 10.0.pow((7.5 * dewpointC) / (237.7 + dewpointC))
        // Station pressure from pressure altitude (standard atmosphere).
        val stationPressureHpa =
            1013.25 * (1 - 6.8756e-6 * pressureAlt).coerceAtLeast(0.1).pow(5.2559)
        val tempK = tempC + 273.15
        val virtualTempK = tempK / (1 - 0.378 * vaporPressureHpa / stationPressureHpa)
        120 * (virtualTempK - tempK)
    } else {
        0.0
    }
    // Step 6: Calculate final density altitude
    return (pressureAlt + tempAdjustment + humidityAdjustment).toInt()
}
fun calculateHumidity(tempC: Double?, dewpointC: Double?): Int {
    if (tempC == null || dewpointC == null) return 0
    val humidity = 100 * exp(
        (17.625 * dewpointC) / (dewpointC + 243.04) -
                (17.625 * tempC) / (tempC + 243.04)
    )
    return humidity.toInt()
}
fun formatClouds(metars: METAR): String {
    val cloudLayers = listOfNotNull(
        metars.skyCover1?.let { cover -> if (metars.cloudBase1 != null) "$cover ${metars.cloudBase1}'" else null },
        metars.skyCover2?.let { cover -> if (metars.cloudBase2 != null) "$cover ${metars.cloudBase2}'" else null },
        metars.skyCover3?.let { cover -> if (metars.cloudBase3 != null) "$cover ${metars.cloudBase3}'" else null },
        metars.skyCover4?.let { cover -> if (metars.cloudBase4 != null) "$cover ${metars.cloudBase4}'" else null }
    )

    return if (cloudLayers.isEmpty()) {
        "Clear skies"
    } else {
        cloudLayers.joinToString(", ")
    }
}
fun metersToFeet(meters: Int): Int = (meters * 3.28084).roundToInt()

// Kept for when the HUD adds Fahrenheit / density-altitude readouts.
@Suppress("unused")
@SuppressLint("DefaultLocale")
fun celsiusToFahrenheit(celsius: Double): Double = String.format("%.1f", celsius * 9 / 5 + 32).toDouble()

class MainActivity : AppCompatActivity(), OnMapReadyCallback, NavigationView.OnNavigationItemSelectedListener {

    var debugLoggingEnabled = true
    private lateinit var mMap: GoogleMap
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var navView: NavigationView
    private lateinit var binding: ActivityMainBinding
    private lateinit var recorder: KMLRecorder
    private lateinit var trackFileLauncher: ActivityResultLauncher<Intent>

    private var airspaceLoaded = false
    private var tfrLoaded = false
    private var metarLoaded = false
    private var sectionalLoaded = false
    private var areTFRsVisible = true
    private var areAirspacesVisible = true
    private var areMetarsVisible = true
    private var sectionalVisible = false
    private var terminalVisible = sectionalVisible
    private var isFollowingUser = false
    private val tfrPolygons = mutableListOf<Polygon>()
    private val airspacePolygons = mutableListOf<Polygon>()

    // SUA features are kept in memory but only the polygons whose bounding box
    // intersects the visible map region are added to the Google Maps. With ~1300
    // features in CONUS, dumping them all at once OOM'd the GL renderer.
    private var suaFeatures: List<Pair<SuaFeature, LatLngBounds>> = emptyList()
    private val drawnSua = mutableMapOf<String, Polygon>()
    // Markers keyed by stationId so updateVisibleMarkers can diff incrementally
    // (skip stations whose data hasn't changed) instead of clearing and re-adding
    // every marker on every call. The signature captures everything that affects
    // visual output — if it matches what's already drawn, the marker is left alone.
    private data class MarkerSignature(val layer: String, val metar: METAR, val taf: TAF?)
    private val markersByStation = mutableMapOf<String, List<Marker>>()
    private val signaturesByStation = mutableMapOf<String, MarkerSignature>()

    // Flight plan visuals — tracked so updateMapWithFlightPlan can clear before redrawing.
    // Without this, every leg advance leaves dead polylines/markers stacked on the map.
    private val flightPlanPolylines = mutableListOf<Polyline>()
    private val flightPlanMarkers = mutableListOf<Marker>()
    // Tracks the last FlightPlan reference rendered to the map so onResume
    // can skip the expensive redraw when the plan hasn't actually changed.
    private var lastRenderedFlightPlan: FlightPlan? = null
    private val tfrPolygonInfo = mutableMapOf<Polygon, MutableList<TFRProperties>>()
    // The TFR list currently drawn, so the flow collector can skip no-op redraws.
    private var lastDrawnTfrs: List<TFRFeature>? = null
    private var metarData: List<METAR> = emptyList()
    private var tafData: List<TAF> = emptyList()
    private var currentLayerName: String = "FlightConditions"
    private var sectionalOverlay: TileOverlay? = null
    private var terminalOverlay: TileOverlay? = null
    private var ifrOverlay: TileOverlay? = null
    private var currentChartMode: ChartMode = ChartMode.VFR
    private var lastKnownUserLocation: Location? = null
    private val activeSpeed = 10
    // Pulled from the selected aircraft's active profile (cruiseTas) on
    // onCreate and refreshed in onResume. Falls back to 95 if no aircraft
    // has been configured yet.
    private var plannedAirSpeed: Int = 95
    private var showVersion = true
    private var showZoom = true
    private lateinit var sharedPrefs: SharedPreferences
    private var isTrafficEnabled = true
    private var hideDistantTraffic = true
    private var isMetarVisible = true
    private val handler = Handler(Looper.getMainLooper())
    private var stratuxStarted = false
    private var stratuxGpsSubscribed = false
    private var isStratuxGpsActive = false
    private var lastStratuxGpsMs = 0L
    private var useStratuxGps = false
    // Latest GPS reading from Stratux, cached so calculateFlightData can pull a
    // better altitude than the phone GPS even when Stratux isn't driving position.
    private var latestStratuxGps: GpsData? = null

    /**
     * Always cache the latest Stratux GPS reading so the HUD altitude can use it.
     * Additionally, if "Use Stratux GPS" is enabled, build a synthetic Location
     * and feed it through handleNewLocation — same path the phone GPS uses.
     */
    private val stratuxGpsListener: (GpsData) -> Unit = { gps ->
        // FixQuality 0 means no fix; ignore those updates entirely.
        if (gps.fixQuality > 0 &&
            gps.latitude.isFinite() && gps.longitude.isFinite() &&
            !(gps.latitude == 0.0 && gps.longitude == 0.0)
        ) {
            latestStratuxGps = gps
            lastStratuxGpsMs = System.currentTimeMillis()

            if (useStratuxGps) {
                val loc = Location("Stratux").apply {
                    latitude = gps.latitude
                    longitude = gps.longitude
                    altitude = gps.altitudeFt / 3.28084           // ft → m
                    speed = (gps.speedKnots * 0.514444).toFloat()  // kt → m/s
                    if (gps.heading in 0.0..360.0) bearing = gps.heading.toFloat()
                    if (gps.horizontalAccuracy.isFinite() && gps.horizontalAccuracy > 0) {
                        accuracy = gps.horizontalAccuracy.toFloat()
                    }
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
                }
                isStratuxGpsActive = true
                handleNewLocation(loc)
            }
        }
    }

    /** True if the Stratux GPS reading is recent enough to trust. */
    private fun stratuxGpsFresh(): Boolean =
        latestStratuxGps != null && System.currentTimeMillis() - lastStratuxGpsMs < 5000
    // Throttle reachability pings so we don't probe Stratux on every GPS callback
    private var lastStratuxProbeMs = 0L
    private val stratuxProbeIntervalMs = 15_000L
    // Throttle isFollowingUser animateCamera — see handleNewLocation for why.
    private var lastFollowAnimateMs = 0L

    // Traffic-label BitmapDescriptors, bounded so the cache can't grow without
    // limit. Stratux pushes ~1 update per aircraft per second, and label text
    // varies with every speed change — without caching we OOM the Maps SDK
    // bitmap pool over time.
    private data class TrafficLabelKey(val text: String, val textColor: Int, val bgColor: Int, val size: Float)
    private val trafficLabelCache = LruCache<TrafficLabelKey, BitmapDescriptor>(200)
    private fun trafficLabelDescriptor(text: String, textColor: Int, bgColor: Int, size: Float): BitmapDescriptor {
        val key = TrafficLabelKey(text, textColor, bgColor, size)
        trafficLabelCache.get(key)?.let { return it }
        val descriptor = BitmapDescriptorFactory.fromBitmap(createTextBitmap(text, textColor, bgColor, size))
        trafficLabelCache.put(key, descriptor)
        return descriptor
    }
    private val trafficMap = mutableMapOf<String, TrafficTarget>()
    // Airplane icon drawn on top of Google Maps' native "my location" blue dot,
    // rotated to GPS track so own-ship heading is visible at a glance.
    private var myLocationMarker: Marker? = null

    // Range rings around own-ship. Radius is set in meters (real-world distance),
    // so Circle re-projects itself on zoom/pan automatically — no manual scaling needed.
    private var rangeRing5nm: Circle? = null
    private var rangeRing10nm: Circle? = null
    // Casing circles: same center/radius, wider black stroke drawn underneath the
    // white ring so the ring reads clearly against both light and dark map layers.
    private var rangeRing5nmCasing: Circle? = null
    private var rangeRing10nmCasing: Circle? = null
    private var rangeRingLabel5nm: Marker? = null
    private var rangeRingLabel10nm: Marker? = null
    private val aircraftMarkers = mutableMapOf<String, Marker>()
    private val aircraftLabels = mutableMapOf<String, Marker>()
    private val aircraftLabelsBottom = mutableMapOf<String, Marker>()
    // Two thresholds, not one:
    //   extrapolation cutoff = stop estimating where the plane is now (short, since
    //     dead-reckoning past a few seconds with no fresh data is unreliable)
    //   prune cutoff         = actually remove the marker (much longer, so a brief
    //     ADS-B signal gap doesn't churn the marker on/off)
    private val extrapolationCutoffSec = 5
    private val pruneCutoffSec = 60
    private val updateRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()

            if (isTrafficEnabled && lastKnownUserLocation != null) {
                for ((hex, marker) in aircraftMarkers) {
                    val target = trafficMap[hex] ?: continue
                    val elapsedSec = (now - target.lastUpdated) / 1000.0
                    // Past extrapolation cutoff: don't move the marker, but leave it
                    // visible. pruneStaleAircraft will clean it up at pruneCutoffSec.
                    if (elapsedSec > extrapolationCutoffSec) continue

                    val predicted = extrapolatePosition(target, elapsedSec)
                    val current = marker.position

                    val smoothLat = (current.latitude * 0.7) + (predicted.latitude * 0.3)
                    val smoothLon = (current.longitude * 0.7) + (predicted.longitude * 0.3)

                    val smoothed = LatLng(smoothLat, smoothLon)
                    marker.position = smoothed
                    aircraftLabels[hex]?.position = smoothed
                    aircraftLabelsBottom[hex]?.position = smoothed
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    private val trafficHandler = Handler(Looper.getMainLooper())
    private val pruneHandler = Handler(Looper.getMainLooper())
    private val pruneRunnable = object : Runnable {
        override fun run() {
            pruneStaleAircraft()
            pruneHandler.postDelayed(this, 30000)  // run every 30 seconds
        }
    }
    private var lastAltitude: Double? = null
    private var lastTime: Long? = null
    private var trackLine: Polyline? = null

    // Historical tracks the user has opened from the Tracks list. Separate
    // from [trackLine] which is the live breadcrumb of the current
    // recording. Tracked so we can wipe them on user request without
    // touching anything else on the map.
    private val loadedTrackPolylines = mutableListOf<Polyline>()
    // (auto-stop hysteresis now lives inside KMLRecorder)
    private val recentRedTargets = mutableMapOf<String, Long>()  // hex → timestamp when red was last true
    private val viewModel: MainViewModel by viewModels()
    private lateinit var markerFactory: MarkerFactory

    companion object {
        private const val LOCATION_PERMISSION_REQUEST_CODE = 1
        private const val NOTIFICATION_PERMISSION_REQUEST_CODE = 2
        // const val ACTIVE_SPEED = 10

        private const val PREF_CHART_MODE = "chart_mode"
        // Legacy boolean we migrate from on first launch with the new selector.
        private const val LEGACY_PREF_SHOW_CHART = "show_chart"
    }
// end vars

    /**
     * Which set of aeronautical chart tiles is currently rendered under the map.
     * Persisted as a string in MapSettings under [PREF_CHART_MODE].
     */
    enum class ChartMode(val label: String) {
        VFR("VFR"),
        IFR("IFR"),
        OFF("OFF");

        companion object {
            fun fromName(name: String?): ChartMode = entries.firstOrNull { it.name == name } ?: VFR
        }
    }

    sealed class MapLayer {
        data object FlightConditions : MapLayer()
        data object Wind : MapLayer()
        data object Temperature : MapLayer()
        data object Altimeter : MapLayer()
        data object Ceiling : MapLayer()
        data object Clouds : MapLayer()
        data object None : MapLayer()

        companion object {
            fun fromName(name: String): MapLayer {
                return when (name) {
                    "FlightConditions" -> FlightConditions
                    "Altimeter" -> Altimeter
                    "Temperature" -> Temperature
                    "Ceiling" -> Ceiling
                    "Clouds" -> Clouds
                    "Wind Barbs" -> Wind
                    "None" -> None
                    else -> FlightConditions
                }
            }
        }
    }

    // print out saved prefs
    private fun prefsDump() {
        val prefNames =
            listOf("FlightPlanPrefs", "MapSettings", "AppPrefs", "SavedLocation", "db_versions")
        for (name in prefNames) {
            val prefs = getSharedPreferences(name, MODE_PRIVATE)
            for ((key, value) in prefs.all) {
                Log.d("PrefsDump", "$name → $key = $value")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ✅ Respect system UI insets
        WindowCompat.setDecorFitsSystemWindows(window, true)

        // keep screen on
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefsDump()
        handler.postDelayed(updateRunnable, 1000)
        //handler.post(updateRunnable)

        // ✅ Initialize View Binding
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // grab preferences
        sharedPrefs = getSharedPreferences("MapSettings", MODE_PRIVATE)

        //areAirspacesVisible = sharedPrefs.getBoolean("show_airspace", true)
        areMetarsVisible = sharedPrefs.getBoolean("show_metars", true)
        //sectionalVisible = sharedPrefs.getBoolean("show_chart", true)
        //terminalVisible = sectionalVisible
        //areTFRsVisible = sharedPrefs.getBoolean("show_tfrs", true)

        // ✅ Load airports from CSV (weather data)
        //loadAirportsFromCSV()

        // ✅ Download databases and load airports
        lifecycleScope.launch {
            DatabaseSyncUtils.syncAirportDatabases(
                this@MainActivity,
                getSharedPreferences("db_versions", MODE_PRIVATE)
            )
            //loadAirportsFromDatabase()
        }

        // side buttons
        // recordButton — toggles manual recording. Auto-start/stop runs
        // independently via maybeAutoStart / maybeAutoStop in the location
        // callback; manual stop sets a cooldown inside the recorder so
        // it won't immediately auto-restart on the next fix.
        val recordButton = binding.recordButton
        recordButton.setOnClickListener {
            if (recorder.isRecording) {
                val saved = recorder.stopManual()
                Toast.makeText(
                    this,
                    saved?.let { "Track saved: ${it.name}" } ?: "Recording stopped",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                recorder.startManual()
                Toast.makeText(this, "Recording started", Toast.LENGTH_SHORT).show()
            }
            recordButton.setColorFilter(if (recorder.isRecording) Color.RED else Color.BLACK)
            syncRecordingService()
        }


        // ✅ Stratux Button
        val stratuxButton = binding.stratuxButton
        stratuxButton.setOnClickListener {
            val intent = Intent(this, StratuxStatusActivity::class.java)
            startActivity(intent)
        }

        // ✅ Flight info button
        val flightPlanButton = binding.flightPlanButton
        val flightInfoLayout = binding.flightInfoLayout
        flightPlanButton.setOnClickListener {
            Log.d("FlightToggle", "Flight Plan button clicked")  // ✅ Log click event

            val isVisible = flightInfoLayout.isVisible
            Log.d(
                "FlightToggle",
                "Current visibility: $isVisible"
            )  // ✅ Log visibility before toggle

            flightInfoLayout.visibility = if (isVisible) View.GONE else View.VISIBLE

            flightInfoLayout.bringToFront()
            flightInfoLayout.requestLayout()

            Log.d(
                "FlightToggle",
                "New visibility: ${flightInfoLayout.visibility}"
            )  // ✅ Log visibility after toggle
        }

        // Repurposed: this button now opens the Flight Plan editor.
        // Nav Log moved inside the editor (the data is plan-derived
        // anyway) so it's reachable from one less screen.
        val navLogButton = binding.navLogButton
        navLogButton.setOnClickListener {
            val intent = Intent(this, FlightPlanActivity::class.java)
            startActivity(intent)
        }

        // ✅ Settings / Options Button
        val settingsButton = binding.settingsButton
        settingsButton.setOnClickListener {
            val intent = Intent(this, SettingsActivity::class.java)
            //trackFileLauncher.launch(intent)
            startActivity(intent)
        }

        // ✅ Follow Button
        val followButton = binding.customCenterButton
        followButton.setOnClickListener {
            isFollowingUser = !isFollowingUser // Toggle the follow mode
            val newColor = if (isFollowingUser) Color.BLACK else Color.RED
            followButton.setColorFilter(newColor)
            if (isFollowingUser) {
                try {
                    fusedLocationClient.lastLocation.addOnSuccessListener { location ->
                        if (location != null) {
                            val currentLatLng = LatLng(location.latitude, location.longitude)

                            // 🔍 Check current zoom level
                            if (::mMap.isInitialized) {
                                val currentZoom = mMap.cameraPosition.zoom
                                val targetZoom =
                                    if (currentZoom < 6f) 9f else currentZoom  // Threshold decision
                                mMap.animateCamera(
                                    CameraUpdateFactory.newLatLngZoom(
                                        currentLatLng,
                                        targetZoom
                                    )
                                )
                            }
                        }
                    }
                    Log.d("MapMove", "Following, Custom Button - Following = $isFollowingUser")
                } catch (e: SecurityException) {
                    e.printStackTrace()
                }
            } else {
                Log.d("MapMove", "NOT Following, Custom Button - Following = $isFollowingUser")
            }
        }

        // ✅ Initialize Navigation Drawer
        drawerLayout = binding.drawerLayout
        navView = binding.navView
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        navView.setNavigationItemSelectedListener(this)

        bindStaleChartBadge()

        // location stuff
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                // Suppress phone GPS only while Stratux GPS is fresh. If Stratux GPS
                // hasn't arrived in 5s, fall back to the phone so the map keeps
                // updating even when Wi-Fi to the Stratux drops.
                if (isStratuxGpsActive &&
                    System.currentTimeMillis() - lastStratuxGpsMs < 5000
                ) return
                isStratuxGpsActive = false
                locationResult.lastLocation?.let { handleNewLocation(it) }
            }
        }

        // location updates
        requestLocationUpdates()

        //Display VERSION
        val versionText = binding.versionText
        if (showVersion) {
            versionText.visibility = View.VISIBLE
        } else {
            versionText.visibility = View.GONE
        }
        versionText.text = getString(
            R.string.app_version,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )

        // Initialize the map
        val mapFragment = supportFragmentManager.findFragmentById(R.id.map) as SupportMapFragment
        mapFragment.getMapAsync(this)

        // load saved layers and preferences
        val sharedPrefs = getSharedPreferences("MapSettings", MODE_PRIVATE)
        currentLayerName =
            sharedPrefs.getString("selectedLayer", "FlightConditions") ?: "FlightConditions"

        Log.d("MapDebug", "Loaded layer: $currentLayerName")

        // initialize spinner and adapter (for weather choices)
        val layerSpinner = binding.layerSelector
        val adapter = ArrayAdapter.createFromResource(
            this,
            R.array.layer_options,
            R.layout.spinner_item
        ).apply {
            setDropDownViewResource(R.layout.spinner_dropdown_item)
        }

        // Apply the custom adapter
        layerSpinner.adapter = adapter

        // ✅ Find index of `currentLayerName` in the array and set selection
        val layers = resources.getStringArray(R.array.layer_options)
        val selectedIndex = layers.indexOf(currentLayerName)
        if (selectedIndex >= 0) {
            layerSpinner.setSelection(selectedIndex)
        }

        // ✅ Set up the listener to save selected layer when changed
        layerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val selectedLayer = parent?.getItemAtPosition(pos).toString()

                if (selectedLayer != currentLayerName) {
                    currentLayerName = selectedLayer
                    saveLayerSelection(selectedLayer)
                    refreshMarkers()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // ADSB stratux
        lastKnownUserLocation?.let { checkStratuxAndConnectIfEnabled(it) }
        //trafficHandler.post(trafficRunnable)

        // prune aircraft that are no longer transmitting
        pruneHandler.post(pruneRunnable)

        //KML Recorder (record gps track)
        recorder = KMLRecorder(this)


        //KML files (for display)
        trackFileLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                if (result.resultCode != RESULT_OK) return@registerForActivityResult
                val data = result.data ?: return@registerForActivityResult
                when {
                    data.getBooleanExtra("clearLoadedTracks", false) -> {
                        clearLoadedTracks()
                        Toast.makeText(this, "Cleared tracks from map", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        data.getStringExtra("selectedTrackFile")?.let { filePath ->
                            loadTrackFromKml(File(filePath))
                        }
                    }
                }
            }
    }
    // end of onCreate

    override fun onResume() {
        super.onResume()
        // Refresh the chart catalog so the Downloads drawer badge reflects any
        // new FAA cycle published since the last app session. Repository caches
        // the result for 24h so this is cheap on repeat opens.
        viewModel.refreshChartCatalog()
        // Pick up any aircraft/profile change made in Settings since we paused.
        refreshPlannedAirSpeedFromAircraft()
        if (::mMap.isInitialized) {
            loadMapPreferences()
            // Returning from FlightPlanActivity (or any child screen) may have
            // changed FlightPlanHolder.currentPlan. Re-render only when it has
            // actually changed, to avoid churning polylines on every resume.
            val current = FlightPlanHolder.currentPlan
            if (current !== lastRenderedFlightPlan) {
                if (current != null) {
                    updateMapWithFlightPlan(current, recenterCamera = true)
                } else {
                    // Plan was cleared — wipe the on-map flight plan visuals
                    flightPlanPolylines.forEach { it.remove() }
                    flightPlanPolylines.clear()
                    flightPlanMarkers.forEach { it.remove() }
                    flightPlanMarkers.clear()
                    // Hide the HUD too — leaving it visible with stale numbers
                    // is confusing once there's no active plan.
                    binding.flightInfoLayout.visibility = View.GONE
                    binding.flightInfoLayout2.visibility = View.GONE
                }
                lastRenderedFlightPlan = current
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(updateRunnable)
        pruneHandler.removeCallbacks(pruneRunnable)
        trafficHandler.removeCallbacksAndMessages(null)
        if (::markerFactory.isInitialized) markerFactory.dispose()
        trafficLabelCache.evictAll()
        // Unregister the location callback. Without this, the FusedLocationProviderClient
        // keeps a reference to the dead activity (memory leak) AND keeps firing onto its
        // callback — so a recreated activity sees both the new and old callbacks fire on
        // every fix, doubling all per-callback work (handleNewLocation, ETA calc, etc.).
        if (::fusedLocationClient.isInitialized && ::locationCallback.isInitialized) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        }
        // The recorder dies with the activity, so don't leave the "recording"
        // notification behind.
        if (recordingServiceRunning) {
            TrackRecordingService.stop(this)
            recordingServiceRunning = false
        }
        super.onDestroy()
        StratuxManager.disconnectAll()
    }

    // settings
    private fun loadMapPreferences() {
        val prefs = getSharedPreferences("MapSettings", MODE_PRIVATE)
        val showAirspace = prefs.getBoolean("show_airspace", true)
        val showTfrs = prefs.getBoolean("show_tfrs", true)
        val showMetars = prefs.getBoolean("show_metars", true)
        val chartMode = loadChartModePref(prefs)

        setLayerVisibility(showAirspace, showTfrs, showMetars, chartMode)
    }

    /**
     * Reads the chart-mode preference, migrating a legacy boolean if present.
     * The boolean predated this 3-way selector; true → VFR, false → OFF.
     */
    private fun loadChartModePref(prefs: SharedPreferences): ChartMode {
        prefs.getString(PREF_CHART_MODE, null)?.let { return ChartMode.fromName(it) }
        if (prefs.contains(LEGACY_PREF_SHOW_CHART)) {
            val legacy = prefs.getBoolean(LEGACY_PREF_SHOW_CHART, true)
            val migrated = if (legacy) ChartMode.VFR else ChartMode.OFF
            prefs.edit { putString(PREF_CHART_MODE, migrated.name) }
            return migrated
        }
        return ChartMode.VFR
    }

    private fun setLayerVisibility(
        showAirspace: Boolean,
        showTfrs: Boolean,
        showMetars: Boolean,
        chartMode: ChartMode,
    ) {
        toggleAirspace(showAirspace)
        updateButtonState(binding.toggleAirspaceButton, showAirspace)

        toggleTFRVisibility(showTfrs)
        updateButtonState(binding.toggleTfrButton, showTfrs)

        toggleMetarVisibility(showMetars)
        updateButtonState(binding.toggleMetarButton, showMetars)

        setChartMode(mMap, chartMode)
    }

    /**
     * Pulls cruise TAS from the currently-selected aircraft profile into
     * [plannedAirSpeed]. No-op (keeps existing value) when nothing is selected
     * or the profile has no cruise TAS set.
     */
    private fun refreshPlannedAirSpeedFromAircraft() {
        val repo = AircraftRepository.get(filesDir)
        val selection = AircraftSelectionStore(this).resolveSelection(repo) ?: return
        val tas = selection.profile.cruiseTas
        if (tas > 0) plannedAirSpeed = tas
    }

    /**
     * Pops the chart-mode menu (VFR / IFR / OFF) anchored to the CHART button.
     * Persists the selection to MapSettings and applies it via [setChartMode].
     */
    private fun showChartModeMenu(anchor: View, prefs: SharedPreferences) {
        val popup = PopupMenu(this, anchor)
        // Inflated from code so we don't need a menu resource file.
        for ((i, mode) in ChartMode.entries.withIndex()) {
            val item = popup.menu.add(0, i, i, mode.label)
            item.isCheckable = true
            item.isChecked = mode == currentChartMode
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            val mode = ChartMode.entries[item.itemId]
            prefs.edit { putString(PREF_CHART_MODE, mode.name) }
            setChartMode(mMap, mode)
            true
        }
        popup.show()
    }

    /**
     * Shows/hides a small red dot on the "Downloads" nav drawer item whenever the
     * ViewModel reports installed charts that have a newer FAA cycle available.
     * The action view itself is just a colored circle (see nav_badge_dot.xml).
     */
    private fun bindStaleChartBadge() {
        val item = navView.menu.findItem(R.id.nav_downloads) ?: return
        val badge = LayoutInflater.from(this)
            .inflate(R.layout.nav_badge_dot, navView, false)
        item.actionView = badge
        badge.visibility = View.GONE

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.staleChartCount.collect { count ->
                    badge.visibility = if (count > 0) View.VISIBLE else View.GONE
                }
            }
        }
    }

    // ✅ Navigation Drawer
    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.nav_downloads -> startActivity(Intent(this, DownloadActivity::class.java))
            R.id.nav_flightplanning -> startActivity(Intent(this, FlightPlanActivity::class.java))
            R.id.nav_settings -> startActivity(Intent(this, SettingsActivity::class.java))
            R.id.nav_tracks -> {
                val intent = Intent(this, TracksActivity::class.java)
                trackFileLauncher.launch(intent)
            }
        }
        drawerLayout.closeDrawers() // ✅ Close drawer after selection
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            drawerLayout.open()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // True while TrackRecordingService has been asked to run.
    private var recordingServiceRunning = false

    /**
     * Starts/stops the foreground service so it mirrors the recorder's state.
     * Cheap enough to call on every fix: it only acts when the state changes.
     * The service is what keeps GPS fixes flowing with the screen off.
     */
    private fun syncRecordingService() {
        val recording = recorder.isRecording
        if (recording == recordingServiceRunning) return
        if (recording) {
            // Android refuses foreground-service starts from the background.
            // If recording began while we weren't visible, try again on the
            // next fix after the app comes back.
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            requestNotificationPermissionIfNeeded()
            TrackRecordingService.start(this)
            recordingServiceRunning = true
        } else {
            TrackRecordingService.stop(this)
            recordingServiceRunning = false
        }
    }

    /** Android 13+: without this the recording notification is silently hidden. */
    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) return
        if (notificationPermissionAsked) return
        notificationPermissionAsked = true
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            NOTIFICATION_PERMISSION_REQUEST_CODE
        )
    }
    private var notificationPermissionAsked = false

    // ✅ Start Location Updates
    private fun requestLocationUpdates() {
        Log.d("LocationUpdate", "requestLocationUpdates was triggered")
        // 1 s GPS interval is plenty for nav, marker tracking, and KML recording.
        // The previous 50 ms (20 Hz) was racing-drone aggressive and drove the
        // Stratux probe + log spam every 50 ms.
        //
        // setMaxUpdateDelayMillis is critical here: without it the OS is
        // free to batch updates and deliver them in clumps. Samsung's
        // battery optimization in particular will hold ~60 s of fixes
        // and dump them at once, which makes the breadcrumb polyline
        // appear to "jump" forward with all-points-at-once. Setting the
        // max delay equal to the interval disables batching.
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000)
            .setMinUpdateIntervalMillis(500)
            .setMaxUpdateDelayMillis(1000)
            .build()

        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                LOCATION_PERMISSION_REQUEST_CODE
            )
            return
        }

        fusedLocationClient.requestLocationUpdates(
            locationRequest,
            locationCallback,
            Looper.getMainLooper()
        )

    }

    // Unwired: planned "clear all tracks" menu/settings action.
    @Suppress("unused")
    private fun deleteAllTracks(context: Context) {
        val trackDir = File(context.getExternalFilesDir(null), "tracks")
        if (trackDir.exists() && trackDir.isDirectory) {
            val deleted = trackDir.listFiles()?.map { it.delete() } ?: emptyList()
            Log.d("TrackCleanup", "Deleted ${deleted.count { it }} track files")
        } else {
            Log.d("TrackCleanup", "Track directory not found")
        }
    }


    // Handles All Calculations for flight planning (via db)
    @SuppressLint("LogTagMismatch")
    private fun calculateFlightData(
        location: Location,
        flightPlan: FlightPlan
    ): FlightData {
        if (flightPlan.legs.isEmpty()) return FlightData.empty()

        // After the last waypoint is auto-advanced past, no leg is active. We still
        // want the HUD to keep updating — distance grows, bearing rotates as the
        // user circles for a go-around or just keeps flying. Fall through to the
        // last leg's destination as the "target" in that case.
        val legs = flightPlan.legs
        val activeIndex = legs.indexOfFirst { it.active && !it.completed }
        val isPostPlan = activeIndex == -1
        val targetIndex = if (isPostPlan) legs.lastIndex else activeIndex
        val targetLeg = legs[targetIndex]

        val userLatLng = LatLng(location.latitude, location.longitude)
        val groundSpeed = location.speed.toDouble() * 1.94384  // m/s → kt
        val altitude = if (stratuxGpsFresh()) {
            latestStratuxGps!!.altitudeFt
        } else {
            location.altitude * 3.28084  // phone-GPS metres → feet
        }

        val wpFrom = targetLeg.from
        val wpTo = targetLeg.to
        val toLatLng = LatLng(wpTo.lat, wpTo.lon)

        // Live magnetic declination at the user's current position. Replaces the
        // per-waypoint stored magVar, which was 0 for USER waypoints (test data)
        // and for the "current location" pseudo-waypoint used in direct-to plans —
        // making the displayed bearing/track effectively TRUE for those legs.
        // Android's GeomagneticField is the WMM under the hood; auto-updates as
        // the user crosses isogonic lines on a long leg.
        val magVar = -android.hardware.GeomagneticField(
            location.latitude.toFloat(),
            location.longitude.toFloat(),
            location.altitude.toFloat(),
            location.time
        ).declination.toDouble()

        val track = location.bearing.toDouble()
        val magneticTrack = (track + magVar + 360) % 360

        val trueCourse = FlightPlanUtils.calculateTrueCourse(
            userLatLng.latitude, userLatLng.longitude,
            toLatLng.latitude, toLatLng.longitude
        )
        val bearingToWp = (trueCourse + magVar + 360) % 360
        val distanceToWp = FlightPlanUtils.calculateDistance(
            userLatLng.latitude, userLatLng.longitude,
            toLatLng.latitude, toLatLng.longitude
        )
        val etaMinutes = calculateETA(distanceToWp, groundSpeed, plannedAirSpeed)
        val eta = formatETA(etaMinutes)

        val legLabel = if (isPostPlan) "Past ${wpTo.name}" else "${wpFrom.name} → ${wpTo.name}"

        // Remaining distance to the *final* waypoint:
        //   distance from the aircraft to the NEXT waypoint (live, just computed)
        //   PLUS the precomputed great-circle distances of every leg *after* the
        //   current one. In the post-plan case there are no subsequent legs, so
        //   it's just distanceToWp.
        val subsequentLegsDistance = legs
            .subList(targetIndex + 1, legs.size)
            .sumOf { it.distanceNM }
        val distanceToDestinationNm = distanceToWp + subsequentLegsDistance
        val finalDestinationName = legs.last().to.name

        // Diagnostic: helps catch a class of bug where the plan ends up
        // with duplicated/overlapping legs or where a synthetic TOC/TOD
        // gets the wrong lat/lon. Spammy at 1Hz — fine to remove once the
        // current DTN/DTD doubling report is fixed.
        if (Log.isLoggable("FlightPlanCalc", Log.DEBUG)) {
            val summary = legs.mapIndexed { i, l ->
                "[$i] ${l.from.name}(${"%.3f".format(l.from.lat)},${"%.3f".format(l.from.lon)})" +
                    "→${l.to.name}(${"%.3f".format(l.to.lat)},${"%.3f".format(l.to.lon)}) " +
                    "${"%.1f".format(l.distanceNM)}nm phase=${l.phase} " +
                    "active=${l.active} completed=${l.completed}"
            }.joinToString("\n  ")
            Log.d(
                "FlightPlanCalc",
                "user=(${"%.3f".format(location.latitude)},${"%.3f".format(location.longitude)}) " +
                    "targetIdx=$targetIndex DTN=${"%.1f".format(distanceToWp)}nm " +
                    "subsequent=${"%.1f".format(subsequentLegsDistance)}nm " +
                    "DTD=${"%.1f".format(distanceToDestinationNm)}nm\n  $summary"
            )
        }

        return FlightData(
            wpLocation = toLatLng,
            currentLeg = legLabel,
            track = magneticTrack,
            bearing = bearingToWp,
            distance = distanceToWp,
            groundSpeed = groundSpeed,
            plannedAirSpeed = plannedAirSpeed,
            altitude = altitude,
            eta = eta,
            waypoints = listOf(wpTo),
            finalDestinationName = finalDestinationName,
            distanceToDestinationNm = distanceToDestinationNm,
        )
    }

    /*private fun calculateFlightData(
        location: Location,
        waypoints: List<Waypoint>?
    : FlightData {
        val dbHelper = AirportDatabaseHelper(this)
        val userLatLng = LatLng(location.latitude, location.longitude)
        val groundSpeed = location.speed.toDouble() * 1.94384  // Convert to knots
        val altitude = location.altitude * 3.28084  // Convert to feet

        val wpName: String = waypoints?.getOrNull(0)?.name ?: "direct"
        val wp2Name: String =
            waypoints?.getOrNull(1)?.name ?: waypoints?.getOrNull(0)?.name ?: "----"

        val wp2 = dbHelper.lookupWaypoint(wp2Name)
        if (wp2 == null || wp2.type == "FIX") {
            Log.i("FlightCalc", "Skipping airport check for FIX: $wp2Name")
            return FlightData.empty()
        }

        val airportInfo = dbHelper.getAirportInfo(wp2Name)
        if (airportInfo == null) {
            Log.e("FlightCalc", "No airport data for $wp2Name")
            return FlightData.empty()
        }

        val wpLocation = LatLng(airportInfo.lat, airportInfo.lon)
        val magVar = airportInfo.magVar

        val track = location.bearing.toDouble()
        //magVar is negative if east, positive if west - calculated in AirportDatabaseHelper
        val magneticTrack = (track + magVar + 360) % 360 // MagVar1

        val bearingWp = calculateBearing(
            this,             // context
            userLatLng,       // current (user) location
            wpLocation,       // target waypoint
            wp2Name           // airport ID to look up magVar
        )

        val distanceWp = calculateDistance(userLatLng, wpLocation)
        val etaMinutes = calculateETA(distanceWp, groundSpeed, plannedAirSpeed)
        val eta = formatETA(etaMinutes)

        return FlightData(
            wpLocation = wpLocation,
            currentLeg = "$wpName → $wp2Name",
            track = magneticTrack,
            bearing = bearingWp,
            distance = distanceWp,
            groundSpeed = groundSpeed,
            plannedAirSpeed = plannedAirSpeed,
            altitude = altitude,
            eta = eta,
            waypoints = waypoints ?: emptyList()
        )
    }*/

    // calculate bearing and distance to next waypoint
/*    private fun calculateBearing(
        context: Context,
        currentLocation: LatLng,
        nextWaypoint: LatLng,
        airportId: String
    ): Double {
        val lat1 = Math.toRadians(currentLocation.latitude)
        val lon1 = Math.toRadians(currentLocation.longitude)
        val lat2 = Math.toRadians(nextWaypoint.latitude)
        val lon2 = Math.toRadians(nextWaypoint.longitude)
        val deltaLon = lon2 - lon1
        val y = sin(deltaLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(deltaLon)
        val bearing = Math.toDegrees(atan2(y, x))

        val dbHelper = AirportDatabaseHelper(context)
        val info = dbHelper.getAirportInfo(airportId)
        val magVar = info?.magVar ?: 0.0  // #2

        // magVar is negative if east, positive if west - calculated in AirportDatabaseHelper
        return (bearing + magVar + 360) % 360 // MagVar2
    }*/

/*    private fun calculateDistance(currentLocation: LatLng, nextWaypoint: LatLng): Double {
        val earthRadiusNM = 3440.065
        val lat1 = Math.toRadians(currentLocation.latitude)
        val lon1 = Math.toRadians(currentLocation.longitude)
        val lat2 = Math.toRadians(nextWaypoint.latitude)
        val lon2 = Math.toRadians(nextWaypoint.longitude)
        val dLat = lat2 - lat1
        val dLon = lon2 - lon1
        val a = sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLon / 2).pow(2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return earthRadiusNM * c  // ✅ Distance in nautical miles (NM)
    }*/

    private fun calculateETA(
        distanceNM: Double,
        groundSpeedKnots: Double,
        plannedAirSpeed: Int
    ): Double {
        return if (groundSpeedKnots > activeSpeed) {
            (distanceNM / groundSpeedKnots) * 60
        } else {
            (distanceNM / plannedAirSpeed) * 60
        }
    }

    @SuppressLint("DefaultLocale")
    private fun formatETA(etaMinutes: Double): String {
        return if (etaMinutes >= 60) {
            val hours = (etaMinutes / 60).toInt()
            val minutes = (etaMinutes % 60).toInt()
            String.format("%d:%02d", hours, minutes)  // ✅ Example: 1:05 (1 hour, 5 min)
        } else {
            val minutes = (etaMinutes).toInt()
            String.format("%d", minutes)  // ✅ Example: "12.5 min"
        }
    }

    // Unwired: kept for a future "total distance" readout in the HUD/plan UI.
    @Suppress("unused")
    private fun calculateTotalDistance(waypoints: List<Waypoint>): Double {
        var totalDistance = 0.0

        for (i in 0 until waypoints.size - 1) {
//            val from = LatLng(waypoints[i].lat, waypoints[i].lon)
//            val to = LatLng(waypoints[i + 1].lat, waypoints[i + 1].lon)
//            totalDistance += FlightPlanUtils.calculateDistance(from, to)
            totalDistance += FlightPlanUtils.calculateDistance(waypoints[i].lat, waypoints[i].lon, waypoints[i + 1].lat, waypoints[i + 1].lon)
        }

        return totalDistance
    }


    @SuppressLint("SetTextI18n")
    private fun updateFlightInfo(data: FlightData) {
        val isPlanningMode = data.groundSpeed < activeSpeed
        val etaColor = if (isPlanningMode) Color.CYAN else Color.WHITE
        val etaDestColor = if (isPlanningMode) Color.CYAN else Color.WHITE

        binding.currentLeg.text = data.currentLeg
        binding.trackText.text = "${data.track.roundToInt()}°"
        binding.bearingText.text = "${data.bearing.roundToInt()}°"
        binding.distanceText.text = "${data.distance.roundToInt()}nm"
        binding.gpsSpeed.text = "${data.groundSpeed.roundToInt()}kt"
        binding.altitudeText.text = "${data.altitude.roundToInt()}"
        binding.etaText.text = data.eta
        binding.etaText.setTextColor(etaColor)

        if (isPlanningMode) {
            binding.trackText.text = "---"
            binding.trackText.setTextColor(Color.WHITE)

        } else {
            // 🔥 Set trackText color based on deviation from bearing
            val delta = abs((data.track - data.bearing + 540) % 360 - 180) // Normalize 0–180
            val trackColor = when {
                delta > 15 -> Color.RED
                delta > 5 -> Color.YELLOW
                else -> Color.WHITE
            }
            binding.trackText.setTextColor(trackColor)
            binding.trackText.text = "${data.track.roundToInt()}°"
        }

        // Final destination panel: name of the LAST waypoint in the plan and
        // total remaining distance/ETA from the current position via all
        // intermediate waypoints. Previously this read data.waypoints, which
        // only ever held the *next* waypoint, so this panel showed wrong values.
        binding.destText.text = data.finalDestinationName
        binding.etaDestText.setTextColor(etaDestColor)
        binding.dtdText.text = "${data.distanceToDestinationNm.roundToInt()}nm"

        val etaToDestMinutes = calculateETA(
            data.distanceToDestinationNm,
            data.groundSpeed,
            data.plannedAirSpeed,
        )
        binding.etaDestText.text = formatETA(etaToDestMinutes)
    }

    @SuppressLint("MissingPermission")
    private fun enableMyLocation() {
        // Intentionally not enabling Google's native "blue dot" location layer:
        // it always renders above custom markers with no way to reorder it,
        // which buries our own ic_plane marker underneath it. The plane
        // marker (updateMyLocationMarker) is our own-position indicator.
    }

    @SuppressLint("PotentialBehaviorOverride")
    override fun onMapReady(googleMap: GoogleMap) {

        mMap = googleMap
        markerFactory = MarkerFactory(mMap, ::formatAirportDetails).also {
            it.areMetarsVisible = areMetarsVisible
        }
        observeViewModel()
        mMap.mapType = GoogleMap.MAP_TYPE_NORMAL // Options: NORMAL, SATELLITE, TERRAIN, HYBRID
        //mMap.isTrafficEnabled = false
        mMap.uiSettings.isTiltGesturesEnabled = false
        mMap.uiSettings.isRotateGesturesEnabled = false
        mMap.uiSettings.isMyLocationButtonEnabled = false
        mMap.setMinZoomPreference(5.0f) // Set minimum zoom out level
        mMap.setMaxZoomPreference(11.0f) // Set maximum zoom in level
        mMap.setInfoWindowAdapter(CustomInfoWindowAdapter(this))

        // Note: not enabling Google's native "blue dot" here (see enableMyLocation) —
        // our own ic_plane marker is the own-position indicator.

        showBottomProgressBar("🚨 Initializing all the things")

        // custom map styles
        try {
            val selectedStyle = MapStyleManager.getStyle(this)
            Log.d("MapStyle", "Loading style: ${selectedStyle.name}")
            googleMap.setMapStyle(
                MapStyleOptions.loadRawResourceStyle(
                    this,
                    selectedStyle.rawResId
                )
            )
        } catch (e: Resources.NotFoundException) {
            Log.e("MapStyle", "Can't find style. Error: ", e)
        }


//        // ✅ Apply the custom dark mode style
//        try {
//            val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
//            if (nightMode == Configuration.UI_MODE_NIGHT_YES) {
//                Google Maps.setMapStyle(MapStyleOptions.loadRawResourceStyle(this, R.raw.map_style_modest))
//            } else {
//                try {
//                    val selectedStyle = MapStyleManager.getStyle(this)
//                    Google Maps.setMapStyle(MapStyleOptions.loadRawResourceStyle(this, selectedStyle.rawResId))
//                } catch (e: Resources.NotFoundException) {
//                    Log.e("MapStyle", "Can't find style. Error: ", e)
//                }
//            }
//        } catch (e: Resources.NotFoundException) {
//            Log.e("MapStyle", "Can't find style. Error: ", e)
//        }

        // Tap any leg line → confirmation dialog asking whether to activate that leg.
        // Each leg's polyline carries its index as a tag; non-leg polylines (runways,
        // etc.) leave tag null and are silently ignored here.
        mMap.setOnPolylineClickListener { polyline ->
            (polyline.tag as? Int)?.let { promptActivateLeg(it) }
        }

        // Set listener for camera movement
        mMap.setOnCameraIdleListener {  //1
            saveMapPosition()
            updateVisibleMarkers(metarData, tafData)
            updateVisibleSua()
            // Optionally show zoom for debug
            if (showZoom) {
                val zoom = mMap.cameraPosition.zoom
                Log.d("ZoomDebug", "Current Zoom Level: $zoom")
                binding.zoomText.text = "Zoom: ${zoom.toInt()}"
                binding.zoomText.visibility = View.VISIBLE
            } else {
                binding.zoomText.visibility = View.GONE
            }
        }

        mMap.setOnCameraMoveStartedListener { reason ->
            // Only disable follow if the move was triggered by a gesture.
            if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) {
                isFollowingUser = false
                val customCenterButton = binding.customCenterButton
                customCenterButton.setColorFilter(Color.RED)
                Log.d("MapDebug", "User manually moved the map. Disabling follow #1")
            }
        }

        //requestLocationUpdates()
        //refreshMarkers()


        val prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE)
        val firstLaunch = prefs.getBoolean("first_launch", true)

        if (firstLaunch) {
            prefs.edit { putBoolean("first_launch", false) }
            val burbank = LatLng(34.1819, -118.3079)
            mMap.moveCamera(CameraUpdateFactory.newLatLngZoom(burbank, 9f))
            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
            //settingsLauncher.launch(intent)
            //showFirstLaunchDialog()
        } else {
            moveToLastSavedLocationOrCurrent()
        }

        // **Load TFR GeoJSON**
        if (!tfrLoaded) {
            loadAndDrawTFR()
            tfrLoaded = true

            val tfrButton = binding.toggleTfrButton
            var isTFRVisible = sharedPrefs.getBoolean("show_tfrs", true)
            // toggle button state based on shared preferences
            updateButtonState(tfrButton, isTFRVisible)
            toggleTFRVisibility(isTFRVisible)

            tfrButton.setOnClickListener {
                isTFRVisible = !isTFRVisible
                // toggle in savedprefs
                sharedPrefs.edit { putBoolean("show_tfrs", isTFRVisible) }
                toggleTFRVisibility(isTFRVisible)
                updateButtonState(tfrButton, isTFRVisible)
            }

            // Handle when user clicks on a TFR
            mMap.setOnPolygonClickListener { polygon ->
                val tfrList = tfrPolygonInfo[polygon]  // Get all TFRs for this polygon

                if (tfrList != null) {
                    if (tfrList.size == 1) {
                        // ✅ Show single TFR pop-up
                        showTfrPopup(this, tfrList[0])
                    } else {
                        // ✅ Show list selection if multiple TFRs exist
                        showTfrSelectionDialog(this, tfrList)
                    }
                }
            }
        }

        // ✅ Only load airspace once
        if (!airspaceLoaded) {
            loadAndDrawAirspace(mMap, this)
            loadAndDrawSua()

            // Initialize the airspace toggle button
            var isAirspaceVisible = sharedPrefs.getBoolean("show_airspace", true)
            val airspaceButton = binding.toggleAirspaceButton
            // toggle button state based on shared preferences
            updateButtonState(airspaceButton, isAirspaceVisible)
            toggleAirspace(isAirspaceVisible)

            airspaceButton.setOnClickListener {
                isAirspaceVisible = !isAirspaceVisible
                // toggle saved prefs
                sharedPrefs.edit { putBoolean("show_airspace", isAirspaceVisible) }
                toggleAirspace(isAirspaceVisible)
                updateButtonState(airspaceButton, isAirspaceVisible)
            }
            airspaceLoaded = true
        }

        // Chart selector (VFR sectional + terminal, IFR en route, or off).
        if (!sectionalLoaded) {
            val vfrSecButton = binding.toggleVfrsecButton
            val initialMode = if (firstLaunch) {
                ChartMode.VFR.also {
                    sharedPrefs.edit { putString(PREF_CHART_MODE, it.name) }
                }
            } else {
                loadChartModePref(sharedPrefs)
            }
            setChartMode(mMap, initialMode)
            vfrSecButton.setOnClickListener { showChartModeMenu(vfrSecButton, sharedPrefs) }
            sectionalLoaded = true
        }

        // ✅ Handle flight plan waypoints — first render after onMapReady,
        // so fit the camera to the plan's bounds. Subsequent redraws
        // (from leg advance) skip the camera fit.
        val flightPlan = FlightPlanHolder.currentPlan

        if (flightPlan != null) {
            updateMapWithFlightPlan(flightPlan, recenterCamera = true)
            lastRenderedFlightPlan = flightPlan
        }

//        val waypoints: ArrayList<Waypoint>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
//            intent.getParcelableArrayListExtra("WAYPOINTS", Waypoint::class.java)
//        } else {
//            @Suppress("DEPRECATION")
//            intent.getParcelableArrayListExtra("WAYPOINTS")
//        }

//        if (!waypoints.isNullOrEmpty()) {
//            updateMapWithWaypoints(waypoints)
//        }

//        val legs = generateLegs(this, waypoints, tas, fuelBurn, cruiseAltitude, windDir, windSpeed)
//        val myFlightPlan = FlightPlan(legs.toMutableList())
//        updateMapWithFlightPlan(myFlightPlan)

        // Draw track line
        updateMapWithTrack()

        // **Load Metars**
        if (!metarLoaded) {
            loadAndDrawMetar()

            // Initialize the metar toggle button
            isMetarVisible = sharedPrefs.getBoolean("show_metars", true)
            val metarButton = binding.toggleMetarButton
            // toggle button state based on shared preferences
            updateButtonState(metarButton, isMetarVisible)

            metarButton.setOnClickListener {
                isMetarVisible = !isMetarVisible
                // toggle in savedprefs
                sharedPrefs.edit { putBoolean("show_metars", isMetarVisible) }
                toggleMetarVisibility(isMetarVisible)
                updateButtonState(metarButton, isMetarVisible)
            }

            // Handle when user clicks on a metar marker
            mMap.setOnMarkerClickListener { marker ->
                val data = marker.tag as? MetarTafData // ✅ Retrieve METAR & TAF together
                if (data != null) {
                    showMetarDialog(data.metar, data.taf)
                }
                true
            }

            // Long-press anywhere on the map → find the nearest airport in
            // the DB and offer to add it to the flight plan. Covers all the
            // airports that don't have a METAR marker (no weather station,
            // private fields, etc.) without paying the cost of carrying
            // 20k+ markers in the layer.
            mMap.setOnMapLongClickListener { latLng ->
                val dbHelper = AirportDatabaseHelper(this)
                val nearest = dbHelper.findNearestAirport(latLng.latitude, latLng.longitude, maxNm = 2.0)
                if (nearest != null) {
                    showAddToPlanDialog(nearest.code)
                } else {
                    Toast.makeText(
                        this,
                        "No airport within 2 nm of that point",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            metarLoaded = true
        }

        // ** try to refresh weather data every 15 mins
        startAutoRefresh(15) // testing seconds

        //read traffic preference
        isTrafficEnabled = sharedPrefs.getBoolean("show_traffic", true)
        hideDistantTraffic = sharedPrefs.getBoolean("hide_distant_traffic", true)

        if (::mMap.isInitialized) {
            checkLocationPermission()
        }

        Handler(Looper.getMainLooper()).postDelayed({
            hideBottomProgressBar()
        }, 3000)
    }
    // End onMapReady

    private fun checkLocationPermission() {
        if (!::mMap.isInitialized) return

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                LOCATION_PERMISSION_REQUEST_CODE
            )
        } else {
            enableMyLocation()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == LOCATION_PERMISSION_REQUEST_CODE &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            checkLocationPermission()
        }
    }

    private fun moveToCurrentLocation() {
        try {
            fusedLocationClient.lastLocation.addOnSuccessListener { location ->
                if (location != null) {
                    val currentLatLng = LatLng(location.latitude, location.longitude)
                    mMap.moveCamera(CameraUpdateFactory.newLatLngZoom(currentLatLng, 10f))
                }
            }
            Log.d("MapMove", "Moving to current position, Following = $isFollowingUser")
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }

    private fun moveToLastSavedLocationOrCurrent() {
        val prefs = getSharedPreferences("SavedLocation", MODE_PRIVATE)
        val savedLat = prefs.getFloat("lat", Float.MIN_VALUE)
        val savedLng = prefs.getFloat("lng", Float.MIN_VALUE)
        val savedZoom = prefs.getFloat("zoom", 10f) // Default zoom level

        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            if (savedLat != Float.MIN_VALUE && savedLng != Float.MIN_VALUE &&
                (savedLat != 0.0f || savedLng != 0.0f)
            ) {
                // ✅ Move to last saved position
                val lastLatLng = LatLng(savedLat.toDouble(), savedLng.toDouble())
                Log.d(
                    "MapDebug",
                    "Moving to saved position: lat=$savedLat, lng=$savedLng, zoom=$savedZoom"
                )
                mMap.moveCamera(CameraUpdateFactory.newLatLngZoom(lastLatLng, savedZoom))
            } else {
                // ✅ No saved position → Move to current location
                Log.d(
                    "MapDebug",
                    "No saved position, moving to current location: lat=$savedLat, lng=$savedLng, zoom=$savedZoom"
                )
                moveToCurrentLocation()
            }
        } else {
            // ✅ Request permission if not granted
            checkLocationPermission()
        }
    }

    private fun saveMapPosition() {
        val prefs = getSharedPreferences("SavedLocation", MODE_PRIVATE)
        val editor = prefs.edit()
        val target = mMap.cameraPosition.target
        editor.putFloat("lat", target.latitude.toFloat())
        editor.putFloat("lng", target.longitude.toFloat())
        editor.putFloat("zoom", mMap.cameraPosition.zoom)
        editor.apply()
        // ✅ Debugging: Check if values are saved
        Log.d(
            "MapDebug",
            "Saved Position: lat=${target.latitude}, lng=${target.longitude}, zoom=${mMap.cameraPosition.zoom}"
        )
    }

    private fun saveLayerSelection(layerName: String) {
        val sharedPrefs = getSharedPreferences("MapSettings", MODE_PRIVATE)
        sharedPrefs.edit {
            putString("selectedLayer", layerName)
        }
        Log.d("MapDebug", "Saved layer: $layerName")
    }

    private fun refreshMarkers() {
        markersByStation.values.flatten().forEach { it.remove() }
        markersByStation.clear()
        signaturesByStation.clear()
        updateVisibleMarkers(metarData, tafData)
    }
    // createDotBitmap, createTextBitmap moved to BitmapHelpers.kt

    private fun startAutoRefresh(intervalMinutes: Long) {
        // ViewModel owns the auto-refresh loop so it survives config changes;
        // the activity re-renders via its flow collector.
        viewModel.startAutoRefresh(intervalMinutes)
    }

    private fun observeViewModel() {
        // Single weather snapshot — one emission per refresh, no double-rebuild.
        // repeatOnLifecycle pauses collection when the activity isn't visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.weather.collect { snapshot ->
                    metarData = snapshot.metars
                    tafData = snapshot.tafs
                    if (::mMap.isInitialized) updateVisibleMarkers(snapshot.metars, snapshot.tafs)
                }
            }
        }
        // TFRs: redraw whenever the repository publishes a new list (launch,
        // then every auto-refresh). Skips the redraw when the same list is
        // re-delivered on resume.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.tfrs.collect { features ->
                    if (::mMap.isInitialized && features !== lastDrawnTfrs) {
                        lastDrawnTfrs = features
                        drawTFRPolygons(mMap, features)
                    }
                }
            }
        }
    }

    // Update markers based on visible map area
    fun Context.isInternetAvailable(): Boolean {
        val connectivityManager =
            getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateVisibleMarkers(metars: List<METAR>, tafs: List<TAF>) {
        if (!::mMap.isInitialized) return
        val visibleBounds = mMap.projection.visibleRegion.latLngBounds
        val currentLayer = MapLayer.fromName(currentLayerName)
        val layerName = currentLayer::class.simpleName ?: "Unknown"
        val tafByStation = tafs.associateBy { it.stationId }

        // What we WANT to be drawn this pass: visible stations keyed by id, with full signature.
        // Visibility is (a) inside the camera's viewport, then (b) real screen-space
        // decluttering — see [declutterStations] — rather than a fixed zoom/tier gate, so
        // dense areas thin out based on actual on-screen crowding at the current zoom/pan
        // instead of hiding entire tiers of airports until the user zooms in close.
        val visibleMetars = metars.filter { visibleBounds.contains(LatLng(it.latitude, it.longitude)) }
        val declutteredMetars = declutterStations(visibleMetars, declutterSpacingPxFor(currentLayer))
        val desired: Map<String, MarkerSignature> = declutteredMetars.associate { metar ->
            metar.stationId to MarkerSignature(layerName, metar, tafByStation[metar.stationId])
        }

        // Drop stations no longer visible OR whose signature changed (data update / layer change)
        val obsolete = signaturesByStation.keys.filter { id -> desired[id] != signaturesByStation[id] }
        obsolete.forEach { id ->
            markersByStation[id]?.forEach { it.remove() }
            markersByStation.remove(id)
            signaturesByStation.remove(id)
        }

        // Add stations that aren't drawn yet (or were just dropped because signature changed)
        desired.forEach { (id, sig) ->
            if (signaturesByStation[id] == sig) return@forEach
            val location = LatLng(sig.metar.latitude, sig.metar.longitude)
            val markers = mutableListOf<Marker>()

            val primary = when (currentLayer) {
                MapLayer.FlightConditions -> markerFactory.createFlightConditionMarker(sig.metar, sig.taf, location)
                MapLayer.Wind -> markerFactory.createMetarDotForWindLayer(sig.metar, location)
                MapLayer.Temperature -> markerFactory.createTemperatureMarker(sig.metar, location)
                MapLayer.Altimeter -> markerFactory.createAltimeterMarker(sig.metar, location)
                MapLayer.Ceiling -> markerFactory.createCeilingMarker(sig.metar, location)
                MapLayer.Clouds -> markerFactory.createCloudMarker(sig.metar, location)
                MapLayer.None -> null
            }
            primary?.let { markers.add(it) }

            if (currentLayer != MapLayer.FlightConditions && currentLayer != MapLayer.None) {
                markerFactory.createMetarDotForWindLayer(sig.metar, location)?.let { markers.add(it) }
            }
            if (currentLayer == MapLayer.Wind) {
                markerFactory.createWindMarker(sig.metar, sig.taf, location)?.let { markers.add(it) }
            }

            if (markers.isNotEmpty()) {
                markersByStation[id] = markers
                signaturesByStation[id] = sig
            }
        }
    }

    // Marker creation methods moved to MarkerFactory.kt
    // celsiusToFahrenheit (returning String) used only by formatAirportDetails below.

    @SuppressLint("DefaultLocale")
    private fun celsiusToFahrenheit(celsius: Double): String {
        return "%.0f".format(celsius * 9 / 5 + 32)
    }

    // Format the weather details for the popup snippet
    private fun formatAirportDetails(metars: METAR): String {
        val ageInMinutes = calculateMetarAge(metars.observationTime)
        val ageText = ageInMinutes?.let { "$it minutes old" } ?: "age unknown"
        // Surface wind removed — pilots can't act on it for an arbitrary
        // airport tapped mid-flight. We'll add it back conditionally for
        // the active flight's destination airport later, where it matters
        // for runway selection.
        return """
        ${getCurrentTimeLocalFormat()} ($ageText)
        Visibility: ${metars.visibility ?: "N/A"} sm
        Clouds: ${formatClouds(metars)}
        Temperature: ${metars.tempC ?: 0.0}°C (${celsiusToFahrenheit(metars.tempC ?: 0.0)}°F)
        Dewpoint: ${metars.dewpointC ?: 0.0}°C (${celsiusToFahrenheit(metars.dewpointC ?: 0.0)}°F)
        Altimeter: ${metars.altimeterInHg ?: 0.0}
        Humidity: ${calculateHumidity(metars.tempC, metars.dewpointC)}%
        DA: ${
            if (metars.elevationM != null && metars.tempC != null && metars.altimeterInHg != null && metars.dewpointC != null) {
                val elevationFeet = metersToFeet(metars.elevationM)
                calculateDensityAltitude(
                    elevationFeet,
                    metars.tempC,
                    metars.altimeterInHg,
                    metars.dewpointC
                )
            } else {
                "N/A"
            }
        }
    """.trimIndent()

    }

    private fun showBottomProgressBar(
        message: String,
        color: Int = ContextCompat.getColor(
            this@MainActivity,
            android.R.color.holo_blue_dark
        )
    ) {
        val progressBar = binding.progressBottomBar
        val progressMessage = binding.progressMessageBottom
        progressMessage.text = message
        progressBar.visibility = View.VISIBLE
        progressBar.setBackgroundColor(color)
    }

    private fun hideBottomProgressBar() {
        binding.progressBottomBar.visibility = View.GONE
    }

    private fun updateButtonState(button: Button, isActive: Boolean) {
        // Change button color based on state
        if (isActive) {
            button.setTextColor(Color.WHITE)
        } else {
            button.setTextColor(Color.GRAY)
        }
    }

    // TFR
    // Kicks off the first download. Drawing happens in observeViewModel's
    // tfrs collector, which also picks up the periodic auto-refresh.
    private fun loadAndDrawTFR() {
        viewModel.refreshTfrs()
    }

    private fun drawTFRPolygons(map: GoogleMap, tfrFeatures: List<TFRFeature>) {
        val dateFormat = SimpleDateFormat("EEEE, MMMM dd, yyyy", Locale.US)
        dateFormat.timeZone = TimeZone.getTimeZone("UTC")
        val currentDate = Date()

        // Clear existing TFR polygons to avoid duplicates
        if (tfrPolygons.isNotEmpty()) {
            tfrPolygons.forEach { it.remove() }
            tfrPolygons.clear()
        }
        tfrPolygonInfo.clear()

        // Add new polygons based on the TFR features
        for (feature in tfrFeatures) {
            val coordinatesList = feature.geometry.coordinates

            // Convert coordinates to a list of LatLng objects
            for (polygon in coordinatesList) {
                var latLngList = polygon.map { LatLng(it[1], it[0]) }.toMutableList()
                val name = feature.properties.description

                // Deduplicate points (remove unnecessary repeats)
                val deduplicatedLatLngList = latLngList.distinct()

                // Ensure the polygon is closed
                if (deduplicatedLatLngList.isNotEmpty() && deduplicatedLatLngList.first() != deduplicatedLatLngList.last()) {
                    latLngList = deduplicatedLatLngList.toMutableList()
                    latLngList.add(deduplicatedLatLngList.first()) // Close the polygon
                }

                // Extract dates from the name field
                val regex = Regex("""(\w+, \w+ \d{1,2}, \d{4}) through (\w+, \w+ \d{1,2}, \d{4})""")
                val match = regex.find(name)
                val strokeColor: Int
                val fillColor: Int

                if (match != null) {
                    val (startDateString) = match.destructured
                    val startDate = dateFormat.parse(startDateString)
                    when {
                        currentDate.before(startDate) -> { // Future TFR
                            strokeColor = Color.argb(255, 255, 128, 0)
                            fillColor = Color.argb(64, 255, 128, 0)
                        }

                        else -> { // Current TFR
                            strokeColor = Color.argb(255, 255, 0, 0)
                            fillColor = Color.argb(64, 255, 0, 0)
                        }
                    }
                } else {
                    // No date found, assume TFR is active
                    strokeColor = Color.argb(255, 255, 0, 0)
                    fillColor = Color.argb(64, 255, 0, 0)
                }
                // Add the TFR to the map
                val mapPolygon = map.addPolygon(
                    PolygonOptions()
                        .addAll(latLngList)
                        .strokeColor(strokeColor)
                        .fillColor(fillColor)
                        .strokeWidth(2f)
                        .visible(areTFRsVisible)
                        .clickable(true)
                )
                tfrPolygons.add(mapPolygon)

                // Store TFR info for later use
                tfrPolygonInfo.getOrPut(mapPolygon) { mutableListOf() }.add(feature.properties)
            }
        }
    }

    private fun formatAltitude(altitude: String): String {
        return when {
            altitude == "0" -> "Surface"  // ✅ Convert "0" to "Surface"
            (altitude.replace(",", "").toIntOrNull()
                ?: 0) >= 90000 -> "Unlimited" // ✅ Convert 90,000+ to "Unlimited"
            altitude.toIntOrNull() != null -> "%,d'".format(
                altitude.replace(",", "").toInt()
            ) // ✅ Add comma + tick
            else -> altitude // ✅ Keep text altitudes unchanged (e.g., "FL600")
        }
    }

    //light
    /*private fun showTfrPopup(context: Context, tfr: TFRProperties) {

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        val outputFormat = SimpleDateFormat("MMM dd, yyyy", Locale.US)
        val currentDate = Date()

        // ✅ Ensure dateEffective and dateExpire are used for date parsing
        val startDateString = if (tfr.dateEffective.isEmpty() || tfr.dateEffective == "null") {
            tfr.dateIssued
        } else {
            tfr.dateEffective
        }
        val startDate = try { dateFormat.parse(startDateString) } catch (_: Exception) { null }
        val endDate = try { dateFormat.parse(tfr.dateExpire) } catch (_: Exception) { null }

        // ✅ Ensure altitudeMin and altitudeMax are treated correctly
        val altitudeInfo = "${formatAltitude(tfr.altitudeMin)} - ${formatAltitude(tfr.altitudeMax)}"

        // ✅ Check if the TFR is active
        val status = if (endDate == null || (startDate != null && currentDate in startDate..endDate)) {
            "Active"
        } else {
            "Inactive"
        }

        // **Set Custom Colors**
        val activeColor = ContextCompat.getColor(context, android.R.color.holo_red_dark)  // Red for Active
        val inactiveColor = ContextCompat.getColor(context, android.R.color.holo_green_dark)  // Green for Inactive
        val altitudeColor = ContextCompat.getColor(context, android.R.color.holo_blue_dark) // Blue for altitude

        // **Create Spannable Title with Custom Colors**
        val tfrHead = SpannableString("$status, $altitudeInfo")

        // Apply color to status
        tfrHead.setSpan(
            ForegroundColorSpan(if (status == "Active") activeColor else inactiveColor),
            0, status.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        // Apply color to altitude info
        tfrHead.setSpan(
            ForegroundColorSpan(altitudeColor),
            status.length + 2, tfrHead.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        val tfrBody = """
            ${tfr.facility} ${tfr.notam} ${tfr.type}
            Effective: ${startDate?.let { outputFormat.format(it) } ?: "Unknown"}
            Description: ${tfr.description}
        """.trimIndent()

        AlertDialog.Builder(context)
            .setTitle(tfrHead)
            .setMessage(tfrBody)
            .setPositiveButton("OK", null)
            .show()
    }*/
    //dark
    @SuppressLint("SetTextI18n")
    private fun showTfrPopup(context: Context, tfr: TFRProperties) {

        val outputFormat = SimpleDateFormat("MMM dd, yyyy", Locale.US)
        val currentDate = Date()

        val startDateString = if (tfr.dateEffective.isEmpty() || tfr.dateEffective == "null") {
            tfr.dateIssued
        } else {
            tfr.dateEffective
        }
        val startDate = parseTfrDate(startDateString)
        val endDate = parseTfrDate(tfr.dateExpire)

        // ✅ Ensure `altitudeMin` and `altitudeMax` are treated correctly
        val altitudeInfo = "${formatAltitude(tfr.altitudeMin)} - ${formatAltitude(tfr.altitudeMax)}"

        // ✅ Check if the TFR is active
        val status =
            if (endDate == null || (startDate != null && currentDate in startDate..endDate)) {
                "Active"
            } else {
                "Inactive"
            }

        // **Set Custom Colors**
        val activeColor =
            ContextCompat.getColor(context, android.R.color.holo_red_dark)  // Red for Active
        val inactiveColor =
            ContextCompat.getColor(context, android.R.color.holo_green_dark)  // Green for Inactive
        val altitudeColor =
            ContextCompat.getColor(context, android.R.color.holo_blue_dark) // Blue for altitude
        val defaultTextColor = Color.LTGRAY  // ✅ Light gray for regular text

        // **Create Spannable Title with Custom Colors**
        val tfrHead = SpannableString("$status, $altitudeInfo")

        // Apply color to status
        tfrHead.setSpan(
            ForegroundColorSpan(if (status == "Active") activeColor else inactiveColor),
            0, status.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        // Apply color to altitude info
        tfrHead.setSpan(
            ForegroundColorSpan(altitudeColor),
            status.length + 2, tfrHead.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        // **Custom Message TextView for better control**
        val messageTextView = TextView(context).apply {
            text = """
            ${tfr.facility} ${tfr.notam} ${tfr.type}
            Effective: ${startDate?.let { outputFormat.format(it) } ?: "Unknown"}
            Description: ${tfr.description}
        """.trimIndent()
            textSize = 14f  // ✅ Smaller text for better readability
            setPadding(60, 20, 40, 20)
            setTextColor(defaultTextColor)  // ✅ Light gray text for dark mode
        }

        // **Custom Layout for Dark Background**
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)  // ✅ Black with transparency
            addView(messageTextView)
        }

        // **Create and show AlertDialog**
        val alertDialog = AlertDialog.Builder(context)
            .setCustomTitle(TextView(context).apply {
                text = tfrHead
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setPadding(60, 30, 40, 10)
                setTextColor(Color.WHITE)  // ✅ Title is always white
                gravity = Gravity.START
            })
            .setView(layout)  // ✅ Custom layout with dark background
            .setPositiveButton("OK", null)
            .create()

        // **Ensure dark background for the entire dialog**
        alertDialog.window?.setBackgroundDrawable(Color.argb(200, 0, 0, 0).toDrawable())

        alertDialog.show()
    }

    private fun showTfrSelectionDialog(context: Context, tfrList: List<TFRProperties>) {
        val tfrTitles = tfrList.map { "${it.notam} - ${it.type}" }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Please Select One")
            .setItems(tfrTitles) { _, which ->
                showTfrPopup(context, tfrList[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleTFRVisibility(visible: Boolean) {
        areTFRsVisible = visible
        tfrPolygons.forEach { it.isVisible = areTFRsVisible }
        Log.d("Toggle", "Saved TFR visibility - set to $areTFRsVisible")
    }

    // AIRSPACE
    private fun loadAndDrawAirspace(map: GoogleMap, context: Context) {
        if (airspacePolygons.isNotEmpty()) return

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                //showBottomProgressBar("🗺️ Loading Airspace Boundaries")
                val inputStream = context.resources.openRawResource(R.raw.airspace)
                val geoJsonString = inputStream.bufferedReader().use { it.readText() }
                val geoJsonObject = JSONObject(geoJsonString)
                val features = geoJsonObject.getJSONArray("features")

                val newPolygons = mutableListOf<Polygon>() // Temporary storage for polygons
                for (i in 0 until features.length()) {
                    val feature = features.getJSONObject(i)
                    val geometry = feature.getJSONObject("geometry")
                    val properties = feature.getJSONObject("properties")
                    val type = geometry.getString("type")

                    if (type == "Polygon") {
                        // GeoJSON polygon = outer ring followed by zero or more holes.
                        val rings = extractPolygonRings(geometry.getJSONArray("coordinates"))
                        if (rings.isEmpty() || rings.first().isEmpty()) continue
                        val polygonOptions = PolygonOptions().addAll(rings.first())
                        rings.drop(1).filter { it.isNotEmpty() }
                            .forEach { polygonOptions.addHole(it) }

                        // Customize polygon style
                        val airspaceTypeCode = properties.optString("TYPE_CODE", "Unknown")
                        if (airspaceTypeCode == "MODE-C") {
                            polygonOptions.strokeColor(Color.argb(90, 200, 63, 200))
                                .strokeWidth(4f)
                        } else if (airspaceTypeCode == "CLASS") {
                            val airspaceClass = properties.optString("LOCAL_TYPE", "Unknown").trim()
                            //Log.d("DEBUG", "Airspace Class: '$airspaceClass'")
                            //Log.d("DEBUG", "Airspace Properties: $properties")

                            when (airspaceClass) {
                                "CLASS_B" -> polygonOptions.strokeColor(Color.argb(128, 0, 64, 255))
                                    .strokeWidth(4f)

                                "CLASS_C" -> polygonOptions.strokeColor(Color.MAGENTA)
                                    .strokeWidth(4f)

                                "CLASS_D", "CLASS_E4" -> polygonOptions.strokeColor(
                                    if (airspaceClass == "CLASS_D") "#0080FF".toColorInt() else "#863F67".toColorInt()
                                ).strokeWidth(4f)
                                    .strokePattern(listOf(Dash(20f), Gap(10f)))
//                                "CLASS_E5" -> polygonOptions.strokeColor(Color.argb(32, 134, 63, 103))
//                                    .strokeWidth(15f)
                                else -> polygonOptions.strokeColor(Color.TRANSPARENT)
                                    .fillColor(Color.argb(0, 0, 0, 0))
                                    .strokeWidth(1f)
                            }
                        }

                        withContext(Dispatchers.Main) {
                            val polygon = map.addPolygon(polygonOptions)
                            polygon.isVisible = areAirspacesVisible
                            newPolygons.add(polygon)
                        }
                    }
                }

                airspacePolygons.addAll(newPolygons) // Add polygons to global list
                //executeNextTask()

            } catch (e: Exception) {
                Log.e("GeoJSON", "Error loading boundaries: ${e.localizedMessage}")
                //showBottomProgressBar("❌ Airspace Boundaries Failed")
                //executeNextTask()
            }
        }
    }

    /** One list of points per ring: index 0 is the outer boundary, the rest are holes. */
    private fun extractPolygonRings(coordinatesArray: JSONArray): List<List<LatLng>> {
        val rings = mutableListOf<List<LatLng>>()
        for (j in 0 until coordinatesArray.length()) {
            val ring = coordinatesArray.getJSONArray(j)
            val points = ArrayList<LatLng>(ring.length())
            for (k in 0 until ring.length()) {
                val coord = ring.getJSONArray(k)
                points.add(LatLng(coord.getDouble(1), coord.getDouble(0)))
            }
            rings.add(points)
        }
        return rings
    }

    private fun toggleAirspace(visible: Boolean) {
        areAirspacesVisible = visible
        airspacePolygons.forEach { it.isVisible = visible }
        if (visible) {
            // (re)populate visible-region SUA polygons
            updateVisibleSua()
        } else {
            // tear down all drawn SUA — cheaper than holding hidden polygons
            drawnSua.values.forEach { it.remove() }
            drawnSua.clear()
        }
        Log.d("Toggle", "Airspace visibility set to $visible")
    }

    // Special Use Airspace (MOA, Restricted, Prohibited). Mirrors loadAndDrawTFR:
    // ViewModel triggers refresh; we cache the parsed features (with precomputed
    // bounding boxes) and let updateVisibleSua add/remove polygons as the camera moves.
    private fun loadAndDrawSua() {
        lifecycleScope.launch {
            try {
                viewModel.refreshSua().join()
                receiveSuaFeatures(viewModel.sua.value)
            } catch (e: Exception) {
                Log.e("MainActivity", "SUA refresh failed: ${e.message}", e)
            }
        }
    }

    private fun receiveSuaFeatures(features: List<SuaFeature>) {
        suaFeatures = features.mapNotNull { f ->
            val bbox = computeBbox(f) ?: return@mapNotNull null
            f to bbox
        }
        Log.d("SUA", "Loaded ${suaFeatures.size} SUA features (bbox-indexed)")
        updateVisibleSua()
    }

    /** Diff drawn SUA polygons against the current visible region. */
    private fun updateVisibleSua() {
        if (!::mMap.isInitialized) return
        if (!areAirspacesVisible) return
        if (suaFeatures.isEmpty()) return

        val visibleBounds = try {
            mMap.projection.visibleRegion.latLngBounds
        } catch (_: Exception) {
            return
        }

        val desired = HashSet<String>(drawnSua.size + 32)
        for ((feature, bbox) in suaFeatures) {
            if (!boundsIntersect(visibleBounds, bbox)) continue
            val key = "${feature.properties.typeCode}|${feature.properties.name}"
            desired += key
            if (drawnSua.containsKey(key)) continue
            addSuaPolygonToMap(feature, key)
        }

        // Remove polygons no longer in the visible region
        val toRemove = drawnSua.keys.filter { it !in desired }
        toRemove.forEach { key ->
            drawnSua[key]?.remove()
            drawnSua.remove(key)
        }
    }

    private fun addSuaPolygonToMap(feature: SuaFeature, key: String) {
        val rings = feature.coordinates
        if (rings.isEmpty()) return
        val outer = rings.first().map { LatLng(it[1], it[0]) }
        val holes = rings.drop(1).map { ring -> ring.map { LatLng(it[1], it[0]) } }

        val opts = PolygonOptions().addAll(outer)
        holes.forEach { opts.addHole(it) }

        // FAA chart conventions, adapted for a Google Maps polygon (no hatching).
        when (feature.properties.typeCode) {
            "MOA" -> opts
                .strokeColor(Color.argb(220, 199, 21, 133))
                .strokeWidth(2f)
                .strokePattern(listOf(Dash(20f), Gap(10f)))
                .fillColor(Color.TRANSPARENT)
            "R" -> opts
                .strokeColor(Color.argb(220, 0, 90, 200))
                .strokeWidth(2f)
                .fillColor(Color.argb(40, 0, 90, 200))
            "P" -> opts
                .strokeColor(Color.argb(230, 200, 30, 30))
                .strokeWidth(3f)
                .fillColor(Color.argb(50, 200, 30, 30))
            else -> opts
                .strokeColor(Color.GRAY)
                .strokeWidth(1.5f)
                .fillColor(Color.TRANSPARENT)
        }
        opts.zIndex(0.5f)

        val polygon = mMap.addPolygon(opts)
        polygon.tag = feature.properties
        drawnSua[key] = polygon
    }

    private fun computeBbox(feature: SuaFeature): LatLngBounds? {
        val outer = feature.coordinates.firstOrNull() ?: return null
        if (outer.isEmpty()) return null
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        for (point in outer) {
            val lon = point[0]
            val lat = point[1]
            if (lat < minLat) minLat = lat
            if (lat > maxLat) maxLat = lat
            if (lon < minLon) minLon = lon
            if (lon > maxLon) maxLon = lon
        }
        return LatLngBounds(LatLng(minLat, minLon), LatLng(maxLat, maxLon))
    }

    /** Axis-aligned overlap test on two LatLngBounds. Doesn't handle antimeridian crossing. */
    private fun boundsIntersect(a: LatLngBounds, b: LatLngBounds): Boolean {
        return a.northeast.latitude >= b.southwest.latitude &&
            b.northeast.latitude >= a.southwest.latitude &&
            a.northeast.longitude >= b.southwest.longitude &&
            b.northeast.longitude >= a.southwest.longitude
    }

    // METAR
    private fun loadAndDrawMetar() {

        lifecycleScope.launch {
            try {
                Log.d("loadAndDrawMetar", "🌦️ Updating Weather Data")
                showBottomProgressBar("🌦️ Downloading Latest Weather Data")

                viewModel.loadCachedWeather().join()
                // markers update reactively via the metars/tafs flow collector
                if (!isInternetAvailable()) {
                    Log.d("loadAndDrawMetar", "❌ No Internet Connection")
                    return@launch
                }

                viewModel.refreshWeather().join()
            } catch (e: Exception) {
                Log.e("METAR_UPDATE", "Error fetching METAR data", e)
                withContext(Dispatchers.Main) {
                    showBottomProgressBar("❌ Weather Data Failed")
                }
            } finally {
                withContext(Dispatchers.Main) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        hideBottomProgressBar()
                    }, 3000)
                }
            }
        }
    }

    //light
    /*private fun showMetarDialog(metar: METAR, taf: TAF?) {
        val messageTextView = TextView(this).apply {
            text = formatAirportDetails(metar)
            textSize = 15f  // ✅ Adjust the text size (Default is ~16sp, so 12sp is smaller)
            setPadding(80, 20, 40, 20)  // ✅ Add padding for better readability
        }
        AlertDialog.Builder(this)
            .setTitle(
                metar.stationId + " - " + metar.flightCategory +
                        (if (taf != null && taf.flightCategory != metar.flightCategory) " (TAF = ${taf.flightCategory})" else "")
            )
            .setView(messageTextView)
            .setPositiveButton("OK", null) // ✅ Closes dialog
            .show()
    }*/
    //dark
    private fun showMetarDialog(metar: METAR, taf: TAF?) {
        // Custom Title TextView (Colored Flight Category)
        val titleTextView = TextView(this).apply {
            val titleText = SpannableStringBuilder()

            // Airport Identifier (Yellow)
            val stationIdStart = titleText.length
            titleText.append(metar.stationId)
            titleText.append(" - ")
            titleText.setSpan(
                ForegroundColorSpan(Color.WHITE),
                stationIdStart,
                titleText.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // Flight Condition (Custom Color based on METAR)
            val flightCategoryStart = titleText.length
            titleText.append(metar.flightCategory)
            val metarColor = when (metar.flightCategory) {
                "VFR" -> Color.GREEN
                "MVFR" -> Color.argb(255, 50, 80, 255)
                "IFR" -> Color.RED
                "LIFR" -> Color.MAGENTA
                else -> Color.WHITE
            }

            titleText.setSpan(
                ForegroundColorSpan(metarColor),
                flightCategoryStart,
                titleText.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // If TAF exists and differs, add the "Becoming" text and TAF condition
            if (taf != null && taf.flightCategory != metar.flightCategory) {
                // "Becoming" text (Yellow)
                val becomingStart = titleText.length
                titleText.append(" → ")
                titleText.setSpan(
                    ForegroundColorSpan(Color.WHITE),
                    becomingStart,
                    titleText.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )

                // TAF Flight Condition (Custom Color based on TAF)
                val tafStart = titleText.length
                titleText.append(taf.flightCategory)
                val tafColor = when (taf.flightCategory) {
                    "VFR" -> Color.GREEN
                    "MVFR" -> Color.argb(255, 50, 80, 255)
                    "IFR" -> Color.RED
                    "LIFR" -> Color.MAGENTA
                    else -> Color.WHITE
                }
                titleText.setSpan(
                    ForegroundColorSpan(tafColor),
                    tafStart,
                    titleText.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            text = titleText
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(80, 40, 40, 10)
            gravity = Gravity.START // ✅ Align title to the left
        }

        // ✅ Custom Message TextView (Smaller Text)
        val messageTextView = TextView(this).apply {
            text = formatAirportDetails(metar)  // ✅ Use your existing function
            textSize = 13f  // ✅ Set smaller text
            setPadding(80, 10, 40, 20)
            setTextColor(Color.LTGRAY)  // ✅ Set text color to light gray
        }

        // ✅ Create a wrapper layout with a semi-transparent (colored) background
        val bgColor = when (metar.flightCategory) {
            "VFR" -> Color.argb(200, 0, 40, 0)
            "MVFR" -> Color.argb(200, 0, 0, 40)
            "IFR" -> Color.argb(200, 40, 0, 0)
            "LIFR" -> Color.argb(200, 40, 0, 40)
            else -> Color.WHITE
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)  // ✅ Black with transparency
            addView(titleTextView)
            addView(messageTextView)
        }

        // ✅ Create and show AlertDialog
        val alertDialog = AlertDialog.Builder(this)
            .setView(layout)  // ✅ Use custom layout
            .setPositiveButton("Close") { dialog, _ -> dialog.dismiss() }
            // Add-to-plan flow: a follow-up dialog with Insert / Add to end /
            // Direct to options so the pilot can drop this airport into the
            // current flight plan without leaving the map.
            .setNeutralButton("Add to plan…") { _, _ -> showAddToPlanDialog(metar.stationId) }
            .create()

        alertDialog.window?.setBackgroundDrawable(bgColor.toDrawable())

        alertDialog.show()
    }

    /** How a tapped airport should be folded into the existing flight plan. */
    private enum class AddToPlanMode { INSERT, APPEND, DIRECT_TO }

    /**
     * Second-step dialog: once the pilot opted to add this airport, ask
     * *how*. Available options depend on plan state — Insert only makes
     * sense with ≥2 existing waypoints, etc. Picking an option commits
     * the change immediately; Cancel does nothing.
     */
    private fun showAddToPlanDialog(stationId: String) {
        val code = stationId.uppercase()
        val flightPlanPrefs = getSharedPreferences("FlightPlanPrefs", MODE_PRIVATE)
        val current = flightPlanPrefs.getString("WAYPOINTS", "") ?: ""
        val existing = current.split("\\s+".toRegex()).filter { it.isNotBlank() }.map { it.uppercase() }

        if (existing.contains(code)) {
            Toast.makeText(this, "$code is already in this plan", Toast.LENGTH_SHORT).show()
            return
        }

        val items = mutableListOf<Pair<String, AddToPlanMode>>()
        when (existing.size) {
            0 -> {
                items += "Start plan with $code" to AddToPlanMode.APPEND
            }
            1 -> {
                items += "Add as destination" to AddToPlanMode.APPEND
                items += "Direct to $code" to AddToPlanMode.DIRECT_TO
            }
            else -> {
                items += "Insert (best position)" to AddToPlanMode.INSERT
                items += "Add to end" to AddToPlanMode.APPEND
                items += "Direct to $code" to AddToPlanMode.DIRECT_TO
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Add $code to flight plan")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                addAirportToPlan(code, items[which].second, existing)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Apply the chosen plan mutation: rebuild the FlightPlan, swap it into
     * the holder, persist the new WAYPOINTS pref, redraw the map, and toast
     * a clear "what just happened" message. Reuses cruise altitude / wind /
     * starting fuel from the existing plan so the user's prior choices stick.
     */
    private fun addAirportToPlan(code: String, mode: AddToPlanMode, existing: List<String>) {
        val newWaypoints = when (mode) {
            AddToPlanMode.INSERT -> insertWithMinDetour(existing, code)
            AddToPlanMode.APPEND -> existing + code
            AddToPlanMode.DIRECT_TO -> listOf(code)
        }
        val newRaw = newWaypoints.joinToString(" ")

        val existingPlan = FlightPlanHolder.currentPlan
        val cruiseAlt = existingPlan?.legs?.firstOrNull()?.cruisingAltitude
        val windDir = existingPlan?.windDir ?: 0
        val windSpeed = existingPlan?.windSpeed ?: 0
        val startingFuel = existingPlan?.startingFuel ?: 0.0

        val newPlan = buildFlightPlanFromText(
            context = this,
            rawText = newRaw,
            cruiseAltitude = cruiseAlt,
            windDir = windDir,
            windSpeed = windSpeed,
            startingFuel = startingFuel,
            currentLocation = lastKnownUserLocation,
        )

        if (newPlan == null || newPlan.legs.isEmpty()) {
            Toast.makeText(this, "Couldn't update flight plan", Toast.LENGTH_SHORT).show()
            return
        }

        FlightPlanHolder.currentPlan = newPlan
        getSharedPreferences("FlightPlanPrefs", MODE_PRIVATE).edit {
            putString("WAYPOINTS", newRaw)
        }
        updateMapWithFlightPlan(newPlan, recenterCamera = false)
        // Keep the reference-equality invariant onResume relies on:
        // lastRenderedFlightPlan must reflect whatever's currently drawn.
        // Without this, returning to the map after editing the plan
        // could short-circuit the "plan was cleared" branch and leave
        // stale polylines on screen.
        lastRenderedFlightPlan = newPlan

        val msg = when (mode) {
            AddToPlanMode.INSERT -> {
                val idx = newWaypoints.indexOf(code)
                val before = newWaypoints.getOrNull(idx - 1) ?: "start"
                val after = newWaypoints.getOrNull(idx + 1) ?: "end"
                "$code inserted between $before and $after"
            }
            AddToPlanMode.APPEND -> {
                if (existing.isEmpty()) "$code — new flight plan started"
                else "$code added as new destination"
            }
            AddToPlanMode.DIRECT_TO -> "Direct to $code — previous waypoints removed"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * Find the insertion position among [existing] (size ≥ 2) that adds
     * the least extra distance to the route. For each candidate slot
     * between waypoints i-1 and i, detour cost = dist(prev,new) +
     * dist(new,next) − dist(prev,next). Lowest wins. Falls back to
     * appending if any waypoint can't be resolved to a lat/lon.
     */
    private fun insertWithMinDetour(existing: List<String>, newCode: String): List<String> {
        if (existing.size < 2) return existing + newCode
        val dbHelper = AirportDatabaseHelper(this)
        val newWp = dbHelper.lookupWaypoint(newCode) ?: return existing + newCode
        val existingWps = existing.map { dbHelper.lookupWaypoint(it) }
        if (existingWps.any { it == null }) return existing + newCode

        var bestIdx = 1
        var bestDetour = Double.MAX_VALUE
        for (i in 1 until existing.size) {
            val prev = existingWps[i - 1]!!
            val next = existingWps[i]!!
            val original = FlightPlanUtils.calculateDistance(prev.lat, prev.lon, next.lat, next.lon)
            val viaNew =
                FlightPlanUtils.calculateDistance(prev.lat, prev.lon, newWp.lat, newWp.lon) +
                FlightPlanUtils.calculateDistance(newWp.lat, newWp.lon, next.lat, next.lon)
            val detour = viaNew - original
            if (detour < bestDetour) {
                bestDetour = detour
                bestIdx = i
            }
        }
        return existing.toMutableList().apply { add(bestIdx, newCode) }
    }

    private fun toggleMetarVisibility(visible: Boolean) {
        areMetarsVisible = visible
        if (::markerFactory.isInitialized) markerFactory.areMetarsVisible = visible
        markersByStation.values.flatten().forEach { it.isVisible = visible }
        Log.d("Toggle", "METAR visibility set to $areMetarsVisible")
    }

    /**
     * Per-airport size/airspace tier, lazy-loaded from APT_BASE the first
     * time the zoom filter runs. See [AirportDatabaseHelper.getAirportTiers]
     * for what each tier represents. Cached for the session — the data
     * doesn't change at runtime.
     */
    private var airportTiers: Map<String, Int>? = null

    private fun stationTier(stationId: String): Int {
        val map = airportTiers ?: AirportDatabaseHelper(this).getAirportTiers()
            .also { airportTiers = it }
        return map[stationId.uppercase()] ?: 4
    }

    /**
     * Minimum on-screen pixel spacing between decluttered station markers,
     * per layer. Text-labeled layers (temp/altimeter/etc.) need much more
     * room than a plain 50px flight-condition dot or nothing overlaps
     * legibly -- see the bitmap sizes in BitmapHelpers.kt/MarkerFactory.kt.
     * Tune by eye; these aren't derived from anything more precise than
     * "bigger than the marker so two of them don't touch."
     */
    private fun declutterSpacingPxFor(layer: MapLayer): Float = when (layer) {
        MapLayer.FlightConditions, MapLayer.Wind -> 44f
        MapLayer.Temperature, MapLayer.Altimeter, MapLayer.Ceiling, MapLayer.Clouds -> 100f
        MapLayer.None -> 44f
    }

    /**
     * Real screen-space decluttering, replacing the old fixed zoom-per-tier
     * gate (which hid the *majority* of the country's stations -- every
     * small non-towered GA field defaults to tier 4 -- behind a zoom level
     * the app's own birds-eye-view zoom range barely reaches, while doing
     * nothing to prevent overlap near the Class B/C hubs it always showed).
     *
     * Always keeps: active IFR/LIFR (safety-relevant at any zoom) and tier
     * 1/2 (Class B/C hubs) regardless of local density. Everything else is
     * walked in tier-priority order and kept only if it's farther than
     * [minSpacingPx] from every already-accepted marker's current on-screen
     * position -- so a crowded area thins out based on actual visual
     * density at the current zoom/pan, evenly across the whole map, rather
     * than being geography-biased toward wherever the big airports are.
     */
    private fun declutterStations(metars: List<METAR>, minSpacingPx: Float): List<METAR> {
        if (!::mMap.isInitialized) return metars
        val projection = mMap.projection

        val alwaysShow = mutableListOf<METAR>()
        val candidates = mutableListOf<METAR>()
        for (m in metars) {
            val fc = m.flightCategory
            if (fc == "IFR" || fc == "LIFR" || stationTier(m.stationId) <= 2) {
                alwaysShow.add(m)
            } else {
                candidates.add(m)
            }
        }
        // Higher-priority (lower tier number) candidates get first claim on a
        // contested spot when two nearby stations can't both fit.
        val sortedCandidates = candidates.sortedBy { stationTier(it.stationId) }

        val acceptedPoints = mutableListOf<Point>()
        for (m in alwaysShow) {
            acceptedPoints.add(projection.toScreenLocation(LatLng(m.latitude, m.longitude)))
        }

        val minSpacingSq = (minSpacingPx * minSpacingPx).toDouble()
        val accepted = mutableListOf<METAR>()
        for (m in sortedCandidates) {
            val pt = projection.toScreenLocation(LatLng(m.latitude, m.longitude))
            val tooClose = acceptedPoints.any { p ->
                val dx = (p.x - pt.x).toDouble()
                val dy = (p.y - pt.y).toDouble()
                dx * dx + dy * dy < minSpacingSq
            }
            if (!tooClose) {
                accepted.add(m)
                acceptedPoints.add(pt)
            }
        }

        return alwaysShow + accepted
    }

    // createWindBarbBitmap moved to BitmapHelpers.kt

    // TILES (aeronautical charts: VFR sectional+terminal, or IFR en route)
    /**
     * Applies the selected [ChartMode], lazily creating tile overlays for any layer
     * that hasn't been added to the map yet. VFR turns on sectional + terminal,
     * IFR turns on en route-low, OFF hides all of them.
     */
    private fun setChartMode(map: GoogleMap, mode: ChartMode) {
        if (sectionalOverlay == null) {
            sectionalOverlay = map.addTileOverlay(
                TileOverlayOptions()
                    .tileProvider(SectionalTileProvider(this))
                    .transparency(0.0f)
                    .zIndex(-1.0f) // base
            )
        }
        if (terminalOverlay == null) {
            terminalOverlay = map.addTileOverlay(
                TileOverlayOptions()
                    .tileProvider(TerminalTileProvider(this))
                    .transparency(0.0f)
                    .zIndex(-0.5f) // over sectional
            )
        }
        if (ifrOverlay == null) {
            ifrOverlay = map.addTileOverlay(
                TileOverlayOptions()
                    .tileProvider(IfrTileProvider(this))
                    .transparency(0.0f)
                    .zIndex(-0.9f) // IFR doesn't coexist with VFR layers
            )
        }

        currentChartMode = mode
        sectionalVisible = mode == ChartMode.VFR
        terminalVisible = mode == ChartMode.VFR
        sectionalOverlay?.isVisible = sectionalVisible
        terminalOverlay?.isVisible = terminalVisible
        ifrOverlay?.isVisible = mode == ChartMode.IFR

        // IFR (en route-low) tiles only go to zoom 11 -- clamp so the overlay
        // can't be zoomed past its available detail into a blank chart.
        map.setMaxZoomPreference(if (mode == ChartMode.IFR) 11.0f else 11.0f)
        map.setMinZoomPreference(if (mode == ChartMode.IFR) 8.0f else 5.0f)

        // Smooth transition when crossing modes.
        sectionalOverlay?.clearTileCache()
        terminalOverlay?.clearTileCache()
        ifrOverlay?.clearTileCache()

        // Button text reflects the chosen mode; updateButtonState handles color.
        binding.toggleVfrsecButton.text = mode.label
        updateButtonState(binding.toggleVfrsecButton, mode != ChartMode.OFF)

        Log.d("Toggle", "Chart mode set to $mode")
    }

    private fun destinationPoint(start: LatLng, distanceNm: Double, bearingDeg: Double): LatLng {
        val earthRadiusNM = 3440.065
        val bearingRad = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(start.latitude)
        val lon1 = Math.toRadians(start.longitude)
        val dOverR = distanceNm / earthRadiusNM

        val lat2 = asin(
            sin(lat1) * cos(dOverR) +
                    cos(lat1) * sin(dOverR) * cos(bearingRad)
        )
        val lon2 = lon1 + atan2(
            sin(bearingRad) * sin(dOverR) * cos(lat1),
            cos(dOverR) - sin(lat1) * sin(lat2)
        )

        return LatLng(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }

    // GPS source
    private fun handleNewLocation(location: Location) {
        lastKnownUserLocation = location
        val userLatLng = LatLng(location.latitude, location.longitude)

        updateMyLocationMarker(userLatLng, location.bearing)

        // ✅ Re-center if following — but only after the map is ready, AND
        // throttle to ~1 Hz max. Stratux GPS can fire at multi-Hz; animating
        // the camera on every fix queues tile work faster than the GL thread
        // can drain, leading to OOM after a minute or two.
        val nowMs = System.currentTimeMillis()
        if (isFollowingUser && ::mMap.isInitialized &&
            nowMs - lastFollowAnimateMs >= 1000L
        ) {
            lastFollowAnimateMs = nowMs
            mMap.animateCamera(
                CameraUpdateFactory.newLatLngZoom(userLatLng, mMap.cameraPosition.zoom)
            )
        }

        // ✅ Start Stratux traffic / GPS (non-blocking for now)
        checkStratuxAndConnectIfEnabled(location)

        // ✅ Auto-recording logic (unchanged)
        val currentTime = location.time
        val currentAltitude = location.altitude
        val speedKnots = location.speed * 1.94384

        var verticalSpeedFpm = 0.0
        if (lastAltitude != null && lastTime != null) {
            val timeDelta = (currentTime - lastTime!!).coerceAtLeast(1)
            val verticalSpeedMps = (currentAltitude - lastAltitude!!) / (timeDelta / 1000.0)
            verticalSpeedFpm = verticalSpeedMps * 196.8504
        }

        // Show VSI in the HUD. Tiny absolute values (sub-50 fpm) are just
        // sensor noise on the ground — show "0" rather than a flickering
        // ±10 fpm. Above that we show signed fpm with sign always present
        // so climbs/descents are visually distinct at a glance.
        binding.vsText.text = if (abs(verticalSpeedFpm) < 50)
            "0"
        else
            "%+d".format(verticalSpeedFpm.roundToInt())

        lastAltitude = currentAltitude
        lastTime = currentTime

        // Recorder owns its own state machine — feed it the data, it
        // decides when to start (takeoff signature), log (passes its own
        // accuracy/decimation filters), and stop (sustained slow + on
        // ground). Auto-start respects manual-stop cooldown internally.
        recorder.maybeAutoStart(location, verticalSpeedFpm)
        recorder.logLocation(location)
        recorder.maybeAutoStop(location)?.let { saved ->
            Toast.makeText(this, "Track saved: ${saved.name}", Toast.LENGTH_LONG).show()
        }
        // Push the live breadcrumb to the map. logLocation already
        // applies the recording's accuracy / time / heading / altitude
        // filters, so this is at most one polyline-points update per
        // accepted fix.
        if (recorder.isRecording) updateMapWithTrack()

        binding.recordButton.setColorFilter(if (recorder.isRecording) Color.RED else Color.BLACK)
        syncRecordingService()

        // ✅ Flight plan leg advancement
        val flightPlan = FlightPlanHolder.currentPlan
        if (flightPlan != null) {
            val advanced = flightPlan.advanceLegIfPast(userLatLng)
            if (advanced) {
                Log.i("FlightPlan", "Leg advanced near $userLatLng")
                updateMapWithFlightPlan(flightPlan)
            }

            // Always recompute and display flight data — even after the last
            // waypoint is "passed", calculateFlightData keeps tracking distance
            // and bearing to the final destination so the HUD stays useful for
            // go-arounds, diversions, etc.
            val flightData = calculateFlightData(location, flightPlan)
            updateFlightInfo(flightData)
        }
    }

//    private fun handleNewLocation(location: Location) {
//        lastKnownUserLocation = location
//
//        val userLatLng = LatLng(location.latitude, location.longitude)
//
//        // Re-center if following
//        is (isFollowingUser) {
//            mMap.animateCamera(
//                CameraUpdateFactory.newLatLngZoom(
//                    userLatLng,
//                    mMap.cameraPosition.zoom
//                )
//            )
//        }
//
//        // Start Stratux traffic / GPS
//        checkStratuxAndConnectIfEnabled(location)
//
//        // Auto-recording logic
//        val currentTime = location.time
//        val currentAltitude = location.altitude
//        val speedKnots = location.speed * 1.94384
//
//        var verticalSpeedFpm = 0.0
//        if (lastAltitude != null && lastTime != null) {
//            val timeDelta = (currentTime - lastTime!!).coerceAtLeast(1)
//            val verticalSpeedMps = (currentAltitude - lastAltitude!!) / (timeDelta / 1000.0)
//            verticalSpeedFpm = verticalSpeedMps * 196.8504
//        }
//
//        lastAltitude = currentAltitude
//        lastTime = currentTime
//
//        if (!recorder.isRecording && speedKnots > 15 && verticalSpeedFpm > 100) {
//            //recorder.start()
//            binding.recordButton.setColorFilter(Color.RED)
//            Log.d("KMLRecorder_main", "Takeoff detected")
//        }
//
//        if (recorder.isRecording) {
//            //recorder.logLocation(location)
//        }
//
//        if (recorder.isRecording && speedKnots < 15 && verticalSpeedFpm < 100) {
//            //recorder.stop()
//            binding.recordButton.setColorFilter(Color.BLACK)
//            Log.d("KMLRecorder_main", "Landing detected")
//        }
//
//        // Flight Plan waypoints
//        val waypoints: ArrayList<Waypoint>? =
//            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
//                intent.getParcelableArrayListExtra("WAYPOINTS", Waypoint::class.java)
//            } else {
//                @Suppress("DEPRECATION")
//                intent.getParcelableArrayListExtra("WAYPOINTS")
//            }
//
//        if (waypoints != null) {
//            if (waypoints.isNotEmpty()) {
//                val flightData = calculateFlightData(location, waypoints)
//                updateFlightInfo(flightData)
//            }
//        }
//    }

    //Traffic markers (stratux)
    private fun checkStratuxAndConnectIfEnabled(loc: Location) {
        // Re-read prefs on every call so Settings toggles take effect immediately.
        // useStratuxGps is the inverse of force_internal_gps: by default we PREFER
        // Stratux GPS when reachable; the user can opt out via the Settings checkbox
        // to fall back to phone GPS (useful when Stratux fix is flaky, indoor, etc.).
        isTrafficEnabled = sharedPrefs.getBoolean("show_traffic", true)
        useStratuxGps = !sharedPrefs.getBoolean("force_internal_gps", false)

        // Nothing to do if neither traffic nor Stratux GPS is wanted.
        if (!isTrafficEnabled && !useStratuxGps) {
            if (stratuxStarted) {
                Log.d("Stratux", "Traffic + GPS disabled in Settings; disconnecting")
                stratuxStarted = false
                StratuxManager.disconnectTraffic()
                clearAllTraffic()
            }
            if (stratuxGpsSubscribed) {
                StratuxManager.removeGpsListener(stratuxGpsListener)
                stratuxGpsSubscribed = false
                isStratuxGpsActive = false
            }
            binding.stratuxButton.setColorFilter(Color.BLACK)
            // Don't keep the probe timer hot — re-enabling should probe immediately.
            lastStratuxProbeMs = 0L
            return
        }

        // Traffic-only-disabled case: tear down traffic but keep GPS subscription
        // logic flowing through the rest of the function.
        if (!isTrafficEnabled && stratuxStarted) {
            stratuxStarted = false
            StratuxManager.disconnectTraffic()
            clearAllTraffic()
        }

        // Synchronous downgrades — apply immediately, regardless of probe throttle.
        // The user just unchecked something in Settings; we shouldn't make them wait
        // up to 15 s for the next probe before unsubscribing.
        if (!useStratuxGps && stratuxGpsSubscribed) {
            Log.d("Stratux", "User forced internal GPS — unsubscribing from Stratux")
            StratuxManager.removeGpsListener(stratuxGpsListener)
            stratuxGpsSubscribed = false
            isStratuxGpsActive = false
            latestStratuxGps = null
            binding.gpsStatusIcon.setColorFilter(Color.BLACK)
            // Reset the probe throttle so toggling back ON triggers an immediate
            // re-subscribe on the next location callback (≤1 s), rather than
            // waiting up to 15 s for the next probe window.
            lastStratuxProbeMs = 0L
        }

        // Throttle: skip the network probe if we ran one recently. Reachability
        // doesn't change faster than the user moves in/out of Wi-Fi range, and the
        // WebSocket already auto-reconnects on drops. Note: this only throttles the
        // *probe* — synchronous teardown above runs every call so toggles in
        // Settings take effect within one location callback.
        val now = System.currentTimeMillis()
        if (now - lastStratuxProbeMs < stratuxProbeIntervalMs) return
        lastStratuxProbeMs = now

        lifecycleScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                try {
                    InetAddress.getByName("192.168.10.1").isReachable(1000)
                } catch (_: Exception) {
                    false
                }
            }
            if (reachable) {
                binding.stratuxButton.setColorFilter(Color.GREEN)
                if (isTrafficEnabled && !stratuxStarted) {
                    Log.d("Stratux", "Stratux reachable, connecting traffic feed")
                    stratuxStarted = true
                    StratuxManager.connectToTraffic { target ->
                        if (!isTrafficEnabled) return@connectToTraffic
                        runOnUiThread {
                            if (isTrafficEnabled) {
                                trafficMap[target.hex] = target
                                // Use the live own-ship position. `loc` is only the fix
                                // from the moment the socket connected; using it made
                                // distance / relative altitude / threat colour go stale.
                                updateAircraftMarker(target, lastKnownUserLocation ?: loc)
                            }
                        }
                    }
                }
                // Subscribe to Stratux GPS only if the user hasn't forced internal.
                // (The unsubscribe path is handled synchronously above, outside the
                // probe throttle, so toggling Settings off takes effect immediately.)
                if (useStratuxGps && !stratuxGpsSubscribed) {
                    Log.d("Stratux", "Subscribing to Stratux GPS")
                    StratuxManager.connectToGps(stratuxGpsListener)
                    stratuxGpsSubscribed = true
                    binding.gpsStatusIcon.setColorFilter(Color.GREEN)
                }
            } else {
                Log.w("Stratux", "Stratux not reachable")
                stratuxStarted = false
                StratuxManager.disconnectTraffic()
                clearAllTraffic()
                if (stratuxGpsSubscribed) {
                    StratuxManager.removeGpsListener(stratuxGpsListener)
                    stratuxGpsSubscribed = false
                }
                isStratuxGpsActive = false
                latestStratuxGps = null
                binding.gpsStatusIcon.setColorFilter(Color.RED)
                binding.stratuxButton.setColorFilter(Color.RED)
            }
        }
    }

    private fun clearAllTraffic() {
        Log.d("Stratux", "clearAllTraffic")
        runOnUiThread {
            aircraftMarkers.values.forEach { it.remove() }
            aircraftLabels.values.forEach { it.remove() }
            aircraftLabelsBottom.values.forEach { it.remove() }
            aircraftMarkers.clear()
            aircraftLabels.clear()
            aircraftLabelsBottom.clear()
            trafficMap.clear()
            lastAircraftUpdateMs.clear()
            lastAircraftLabelText.clear()
        }
    }

    private fun extrapolatePosition(target: TrafficTarget, seconds: Double): LatLng {
        val earthRadiusNM = 3440.065
        val distanceNm = (target.speedKts / 3600.0) * seconds
        val bearingRad = Math.toRadians(target.course.toDouble())
        val latRad = Math.toRadians(target.lat)
        val lonRad = Math.toRadians(target.lon)

        val newLat = asin(
            sin(latRad) * cos(distanceNm / earthRadiusNM) +
                    cos(latRad) * sin(distanceNm / earthRadiusNM) * cos(bearingRad)
        )

        val newLon = lonRad + atan2(
            sin(bearingRad) * sin(distanceNm / earthRadiusNM) * cos(latRad),
            cos(distanceNm / earthRadiusNM) - sin(latRad) * sin(newLat)
        )

        return LatLng(Math.toDegrees(newLat), Math.toDegrees(newLon))
    }
    private fun estimateTimeToConflict(
        ownLocation: Location,
        trafficLocation: Location,
        ownSpeedMps: Float,
        trafficSpeedKts: Int
    ): Int? {
        val distanceMeters = ownLocation.distanceTo(trafficLocation)
        val trafficSpeedMps = trafficSpeedKts * 0.514444
        val closingSpeed = (ownSpeedMps + trafficSpeedMps)

        if (closingSpeed <= 0) return null
        return (distanceMeters / closingSpeed).toInt()
    }

    private fun TrafficTarget.toLocation(): Location {
        return Location("traffic").apply {
            latitude = this@toLocation.lat
            longitude = this@toLocation.lon
        }
    }

    // Throttle and dedup aircraft updates so a chatty Stratux feed doesn't
    // overwhelm the Maps SDK with setIcon/position calls. The smoothing
    // updateRunnable continues to interpolate position at 1 Hz between updates.
    private val lastAircraftUpdateMs = mutableMapOf<String, Long>()
    private val lastAircraftLabelText = mutableMapOf<String, Pair<String, String>>()
    private val aircraftUpdateMinIntervalMs = 250L

    private fun updateAircraftMarker(target: TrafficTarget, location: Location) {
        // Throttle per-aircraft updates. Stratux can push the same target several
        // times per second; we don't need to thrash the GMS Maps process at that rate.
        val nowThrottle = System.currentTimeMillis()
        val lastUpdate = lastAircraftUpdateMs[target.hex] ?: 0L
        if (nowThrottle - lastUpdate < aircraftUpdateMinIntervalMs) return
        lastAircraftUpdateMs[target.hex] = nowThrottle

        val position = LatLng(target.lat, target.lon)
        val myAltitudeFt = (location.altitude * 3.28084)
        val altDiffFt = (target.altitudeFt - myAltitudeFt)
        val altDiffHundreds = (altDiffFt / 100).toInt()
        val timeToConflict = estimateTimeToConflict(location, target.toLocation(), location.speed, target.speedKts)
        val now = System.currentTimeMillis()
        val distanceMeters = location.distanceTo(target.toLocation())
        val distanceNauticalMiles = distanceMeters / 1852.0

        // Re-read prefs every update so toggling Settings takes effect without restart.
        // 30 nm horizontal default is a more useful range for typical Stratux reception
        // (was 15 nm, which silently filtered out most of what the receiver was seeing).
        hideDistantTraffic = sharedPrefs.getBoolean("hide_distant_traffic", true)
        if (hideDistantTraffic) {
            val horizontalDistanceNm = target.distanceNm
            val verticalDistanceFt = abs(target.altitudeFt - (location.altitude * 3.28084))
            val isDistant = horizontalDistanceNm > 30 || verticalDistanceFt > 3500

            if (isDistant) {
                aircraftMarkers[target.hex]?.isVisible = false
                aircraftLabels[target.hex]?.isVisible = false
                aircraftLabelsBottom[target.hex]?.isVisible = false
                return // Skip further updates for distant traffic
            } else {
                // Came back into range — restore visibility (may have been hidden by
                // a previous distant update on the same target).
                aircraftMarkers[target.hex]?.isVisible = true
                aircraftLabels[target.hex]?.isVisible = true
                aircraftLabelsBottom[target.hex]?.isVisible = true
            }
        }

        // Determine threat level
        val isRed = abs(altDiffFt) <= 1200 && (
                distanceNauticalMiles <= 1.3 || (timeToConflict != null && timeToConflict <= 25)
                )

        val isYellow = abs(altDiffFt) <= 1200 && (
                distanceNauticalMiles <= 2.0 || (timeToConflict != null && timeToConflict <= 45)
                )

        val altColor = when {
            isRed -> {
                recentRedTargets[target.hex] = now
                Color.RED
            }
            recentRedTargets[target.hex]?.let { now - it < 15_000 } == true -> {
                Color.YELLOW
            }
            isYellow -> Color.YELLOW
            else -> Color.CYAN
        }

        val altString = when {
            altDiffHundreds > 0 -> "+$altDiffHundreds"
            // Negative numbers already carry their own minus sign.
            altDiffHundreds < 0 -> "$altDiffHundreds"
            else -> "same"
        }

        val arrow = when {
            target.verticalSpeed > 100 -> " ↑"
            target.verticalSpeed < -100 -> " ↓"
            else -> ""
        }

        val labelTextTop = "$altString$arrow"
        val labelTextBottom = "${target.tail}  ${target.speedKts}kt"

        val marker = aircraftMarkers[target.hex]
        val labelMarker = aircraftLabels[target.hex]
        val labelBottomMarker = aircraftLabelsBottom[target.hex]

        if (marker != null && labelMarker != null && labelBottomMarker != null) {
            marker.position = position
            marker.rotation = target.course.toFloat()

            // Skip setIcon if the label text hasn't changed — most updates only
            // change position, not the displayed alt-diff or speed strings.
            // setIcon is a Maps SDK boundary call; calling it 5–10×/s when text
            // is identical is the main reason traffic was OOMing the GL thread.
            val previousLabels = lastAircraftLabelText[target.hex]
            val topChanged = previousLabels?.first != labelTextTop
            val bottomChanged = previousLabels?.second != labelTextBottom

            labelMarker.position = position
            if (topChanged) {
                labelMarker.setIcon(
                    trafficLabelDescriptor(labelTextTop, altColor, Color.argb(180, 0, 0, 0), 30F)
                )
            }

            labelBottomMarker.position = position
            if (bottomChanged) {
                labelBottomMarker.setIcon(
                    trafficLabelDescriptor(labelTextBottom, altColor, Color.argb(180, 0, 0, 0), 26F)
                )
            }

            if (topChanged || bottomChanged) {
                lastAircraftLabelText[target.hex] = labelTextTop to labelTextBottom
            }
        } else {
            val labelTopDescriptor = trafficLabelDescriptor(labelTextTop, altColor, Color.argb(180, 0, 0, 0), 30F)
            val labelBottomDescriptor = trafficLabelDescriptor(labelTextBottom, altColor, Color.argb(180, 0, 0, 0), 26F)
            lastAircraftLabelText[target.hex] = labelTextTop to labelTextBottom
            val newMarker = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, 0.5f)
                    .rotation(target.course.toFloat())
                    .icon(vectorToBitmap(this, R.drawable.arrow2))
            )

            val newLabelTop = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, 1.5f)
                    .icon(labelTopDescriptor)
            )

            val newLabelBottom = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, -0.8f)
                    .icon(labelBottomDescriptor)
            )

            if (newMarker != null && newLabelTop != null && newLabelBottom != null) {
                aircraftMarkers[target.hex] = newMarker
                aircraftLabels[target.hex] = newLabelTop
                aircraftLabelsBottom[target.hex] = newLabelBottom
            }
        }

    }

/*    private fun updateAircraftMarker(target: TrafficTarget, location: Location) {

        val position = LatLng(target.lat, target.lon)
        val myAltitudeFt = (location.altitude * 3.28084)
        val altDiff = ((target.altitudeFt - myAltitudeFt) / 100).toInt()

        val altString = if (altDiff > 0) "+$altDiff" else if (altDiff < 0) "-$altDiff" else "same"
        val altColor = if (altDiff in -5..5) Color.RED else if (altDiff in -10..10) Color.YELLOW else Color.CYAN
        val arrow = when {
            target.verticalSpeed > 100 -> " ↑"
            target.verticalSpeed < -100 -> " ↓"
            else -> ""
        }

        val labelTextTop = "$altString$arrow"
        val labelBitmapTop = createTextBitmap(labelTextTop, altColor, Color.argb(180, 0, 0, 0), 30F)

        val labelTextBottom = "${target.tail}  ${target.speedKts}kt"
        val labelBitmapBottom =
            createTextBitmap(labelTextBottom, altColor, Color.argb(180, 0, 0, 0), 26F)

        val marker = aircraftMarkers[target.hex]
        val labelMarker = aircraftLabels[target.hex]
        val labelBottomMarker = aircraftLabelsBottom[target.hex]

        if (marker != null && labelMarker != null && labelBottomMarker != null) {
            marker.position = position
            marker.rotation = target.course.toFloat()

            labelMarker.position = position
            labelMarker.setIcon(BitmapDescriptorFactory.fromBitmap(labelBitmapTop))

            labelBottomMarker.position = position
            labelBottomMarker.setIcon(BitmapDescriptorFactory.fromBitmap(labelBitmapBottom))
        } else {
            val newMarker = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, 0.5f)
                    .rotation(target.course.toFloat())
                    .icon(vectorToBitmap(this, R.drawable.arrow2))
            )

            val newLabelTop = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, 1.5f)
                    .icon(BitmapDescriptorFactory.fromBitmap(labelBitmapTop))
            )

            val newLabelBottom = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, -0.8f)
                    .icon(BitmapDescriptorFactory.fromBitmap(labelBitmapBottom))
            )

            if (newMarker != null && newLabelTop != null && newLabelBottom != null) {
                aircraftMarkers[target.hex] = newMarker
                aircraftLabels[target.hex] = newLabelTop
                aircraftLabelsBottom[target.hex] = newLabelBottom
            }
        }
    }*/

    private fun pruneStaleAircraft() {
        val cutoff = System.currentTimeMillis() - 1000L * pruneCutoffSec
        val staleTargets = trafficMap.filterValues { it.lastUpdated < cutoff }
        Log.d(
            "TrafficPrune",
            "Total aircraft: ${aircraftMarkers.size}, Stale aircraft: ${staleTargets.size}"
        )

        if (!debugLoggingEnabled) {
            Log.d("TrafficPrune", "Total aircraft: ${aircraftMarkers.size}")
            Log.d("TrafficPrune", "Stale aircraft: ${staleTargets.size}")
            Log.d(
                "TrafficPrune",
                "Markers: ${aircraftMarkers.size}, Labels: ${aircraftLabels.size}, Bottom Labels: ${aircraftLabelsBottom.size}"
            )


            staleTargets.forEach { (hex, target) ->
                Log.d(
                    "TrafficPrune",
                    "🗑 Stale: $hex (${target.tail}) last seen ${System.currentTimeMillis() - target.lastUpdated}ms ago"
                )
            }

            trafficMap.forEach { (hex, target) ->
                Log.d(
                    "TrafficPrune",
                    "🛩 Active: $hex (${target.tail}) last seen ${System.currentTimeMillis() - target.lastUpdated}ms ago"
                )
            }
        }

        for ((hex, _) in staleTargets) {
            aircraftMarkers[hex]?.remove()
            aircraftLabels[hex]?.remove()
            aircraftLabelsBottom[hex]?.remove()

            aircraftMarkers.remove(hex)
            aircraftLabels.remove(hex)
            aircraftLabelsBottom.remove(hex)
            trafficMap.remove(hex)
            lastAircraftUpdateMs.remove(hex)
            lastAircraftLabelText.remove(hex)
        }
    }

    private fun vectorToBitmap(
        context: Context,
        drawableResId: Int,
        sizeDp: Int
    ): BitmapDescriptor {
        val drawable = AppCompatResources.getDrawable(context, drawableResId)
            ?: error("Drawable not found")

        val sizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            sizeDp.toFloat(),
            context.resources.displayMetrics
        ).toInt()

        drawable.setBounds(0, 0, sizePx, sizePx)

        val bitmap = createBitmap(sizePx, sizePx)

        drawable.draw(Canvas(bitmap))
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }
    private fun updateMyLocationMarker(position: LatLng, bearingDegrees: Float) {
        if (!::mMap.isInitialized) return
        val marker = myLocationMarker
        if (marker != null) {
            marker.position = position
            marker.rotation = bearingDegrees
        } else {
            myLocationMarker = mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .anchor(0.5f, 0.5f)
                    .rotation(bearingDegrees)
                    .flat(true)
                    .icon(vectorToBitmap(this, R.drawable.ic_plane, 40))
//                    .icon(vectorToBitmap(this, R.drawable.ic_plane))
            )
        }
        updateRangeRings(position)
    }

    private val nmToMeters = 1852.0

    private fun updateRangeRings(position: LatLng) {
        val ring5 = rangeRing5nm
        val ring10 = rangeRing10nm
        if (ring5 != null && ring10 != null) {
            ring5.center = position
            ring10.center = position
            rangeRing5nmCasing?.center = position
            rangeRing10nmCasing?.center = position
        } else {
            val strokeColor = Color.argb(200, 255, 255, 255)
            val casingColor = Color.argb(200, 0, 0, 0)
            rangeRing5nmCasing = mMap.addCircle(
                CircleOptions()
                    .center(position)
                    .radius(5.0 * nmToMeters)
                    .strokeColor(casingColor)
                    .strokeWidth(6f)
                    .fillColor(Color.TRANSPARENT)
                    .zIndex(0.89f)
            )
            rangeRing5nm = mMap.addCircle(
                CircleOptions()
                    .center(position)
                    .radius(5.0 * nmToMeters)
                    .strokeColor(strokeColor)
                    .strokeWidth(3f)
                    .fillColor(Color.TRANSPARENT)
                    .zIndex(0.9f)
            )
            rangeRing10nmCasing = mMap.addCircle(
                CircleOptions()
                    .center(position)
                    .radius(10.0 * nmToMeters)
                    .strokeColor(casingColor)
                    .strokeWidth(6f)
                    .fillColor(Color.TRANSPARENT)
                    .zIndex(0.89f)
            )
            rangeRing10nm = mMap.addCircle(
                CircleOptions()
                    .center(position)
                    .radius(10.0 * nmToMeters)
                    .strokeColor(strokeColor)
                    .strokeWidth(3f)
                    .fillColor(Color.TRANSPARENT)
                    .zIndex(0.9f)
            )
        }

        // Labels sit at the ring's north point so they stay legible regardless
        // of own-ship heading (the rings themselves aren't rotated with track).
        val labelPos5 = destinationPoint(position, 5.0, 0.0)
        val labelPos10 = destinationPoint(position, 10.0, 0.0)

        val label5 = rangeRingLabel5nm
        val label10 = rangeRingLabel10nm
        if (label5 != null && label10 != null) {
            label5.position = labelPos5
            label10.position = labelPos10
        } else {
            val labelIcon5 = BitmapDescriptorFactory.fromBitmap(
                createTextBitmap("5nm", Color.WHITE, Color.argb(160, 0, 0, 0), 26F)
            )
            val labelIcon10 = BitmapDescriptorFactory.fromBitmap(
                createTextBitmap("10nm", Color.WHITE, Color.argb(160, 0, 0, 0), 26F)
            )
            rangeRingLabel5nm = mMap.addMarker(
                MarkerOptions()
                    .position(labelPos5)
                    .anchor(0.5f, 0.5f)
                    .icon(labelIcon5)
                    .zIndex(0.95f)
            )
            rangeRingLabel10nm = mMap.addMarker(
                MarkerOptions()
                    .position(labelPos10)
                    .anchor(0.5f, 0.5f)
                    .icon(labelIcon10)
                    .zIndex(0.95f)
            )
        }
    }

    private fun vectorToBitmap(context: Context, vectorResId: Int): BitmapDescriptor {
        val vectorDrawable = ContextCompat.getDrawable(context, vectorResId)!!
        val bitmap = createBitmap(vectorDrawable.intrinsicWidth, vectorDrawable.intrinsicHeight)
        val canvas = Canvas(bitmap)
        vectorDrawable.setBounds(0, 0, canvas.width, canvas.height)
        vectorDrawable.draw(canvas)
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    /**
     * Sync the live breadcrumb polyline to the recorder's current path.
     * Called once at map-ready (creates an initially-empty polyline) and
     * then on every location fix while recording. Mutates the existing
     * polyline instead of removing+re-adding it — keeps per-fix cost
     * tiny even on long flights.
     */
    private fun updateMapWithTrack() {
        if (!::mMap.isInitialized) return
        val path = recorder.getLatLngPath()
        val line = trackLine
        if (line == null) {
            trackLine = mMap.addPolyline(
                PolylineOptions()
                    .addAll(path)
                    .width(2.5f)
                    .color(Color.RED)
                    .zIndex(1.5f)
            )
        } else {
            line.points = path
        }
    }

    // draw track lines
    private fun loadTrackFromKml(file: File) {
        // Use the same robust regex-based extractor the Tracks list uses
        // for summaries — handles both the current LineString-only KML
        // and the old buggy format with Placemarks accidentally nested
        // inside the coordinates block.
        val path = try {
            TrackSummaryParser.parsePoints(file)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Failed to load track.", Toast.LENGTH_SHORT).show()
            return
        }
        if (path.isEmpty()) {
            Toast.makeText(this, "No track data found.", Toast.LENGTH_SHORT).show()
            return
        }
        // Single-track view: clear any previously-loaded tracks first.
        // Layered comparison would be nice eventually, but most of the
        // time the pilot wants to look at one flight at a time, and
        // accumulating polylines without a way to clear was the bug
        // that prompted this fix.
        clearLoadedTracks()
        val polyline = mMap.addPolyline(
            PolylineOptions()
                .addAll(path)
                .width(5f)
                .color(Color.GREEN)
        )
        loadedTrackPolylines += polyline
        mMap.moveCamera(CameraUpdateFactory.newLatLngZoom(path.first(), 10f))
    }

    private fun clearLoadedTracks() {
        loadedTrackPolylines.forEach { it.remove() }
        loadedTrackPolylines.clear()
    }

    private fun promptActivateLeg(index: Int) {
        val flightPlan = FlightPlanHolder.currentPlan ?: return
        val leg = flightPlan.legs.getOrNull(index) ?: return
        if (leg.active && !leg.completed) return  // already active, nothing to do

        AlertDialog.Builder(this)
            .setTitle("Activate this leg?")
            .setMessage("Activate the leg to ${leg.to.name}?")
            .setPositiveButton("Activate") { _, _ ->
                if (flightPlan.activateLeg(index)) {
                    Log.i("FlightPlan", "Manually activated leg ${index + 1} → ${leg.to.name}")
                    updateMapWithFlightPlan(flightPlan)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    //Flight plan markers, waypoints, LEGS
    // [recenterCamera] = true on initial activate, false on leg-advance redraws.
    // newLatLngBounds is expensive — it triggers a full tile reload of the new
    // viewport, and on each advance during a flight that's the wrong behavior
    // anyway (the user wants the camera to stay where they put it).
    private fun updateMapWithFlightPlan(flightPlan: FlightPlan, recenterCamera: Boolean = false) {
        // Guard: handleNewLocation can fire before onMapReady completes,
        // especially when an already-active flight plan auto-advances on
        // the first location fix (e.g. starting waypoint = current position).
        if (!::mMap.isInitialized) return
        val latLngList = mutableListOf<LatLng>()
        val waypointNames = mutableListOf<String>()
        val dbHelper = AirportDatabaseHelper(this)

        // If there are no legs but only one waypoint, treat it as a direct-to flight
//        if (ActivityCompat.checkSelfPermission(
//                this,
//                Manifest.permission.ACCESS_FINE_LOCATION
//            ) != PackageManager.PERMISSION_GRANTED && ActivityCompat.checkSelfPermission(
//                this,
//                Manifest.permission.ACCESS_COARSE_LOCATION
//            ) != PackageManager.PERMISSION_GRANTED
//        ) {
//            return
//        }

        // Clear any previously-drawn flight plan visuals before redrawing.
        // Without this, every leg advance accumulates dead polylines and markers.
        flightPlanPolylines.forEach { it.remove() }
        flightPlanPolylines.clear()
        flightPlanMarkers.forEach { it.remove() }
        flightPlanMarkers.clear()

        flightPlan.legs.forEachIndexed { index, leg ->
            val fromLatLng =  LatLng(leg.from.lat, leg.from.lon)
            val toLatLng = LatLng(leg.to.lat, leg.to.lon)

            val legColor = when {
                leg.completed -> Color.LTGRAY
                leg.active -> Color.MAGENTA
                else -> Color.CYAN
            }

            // Every leg is tappable so the user can jump forward or back; the click
            // listener prompts before changing state. The wider black border is also
            // clickable so taps near the edge of the line still register.
            val legLineOpts = PolylineOptions()
                .add(fromLatLng, toLatLng)
                .color(legColor)
                .width(10f)
                .zIndex(2f)
                .clickable(true)

            val legBorderOpts = PolylineOptions()
                .add(fromLatLng, toLatLng)
                .color(Color.BLACK)
                .width(12f)
                .zIndex(1f)
                .clickable(true)

            val border = mMap.addPolyline(legBorderOpts).also { it.tag = index }
            val line = mMap.addPolyline(legLineOpts).also { it.tag = index }
            flightPlanPolylines += border
            flightPlanPolylines += line

            // Draw waypoint dots
            for (wp in listOf(leg.from, leg.to)) {
                val style = MarkerStyle(
                    size = 40,
                    fillColor = when (wp.type) {
                        "NAVAID" -> Color.CYAN
                        "FIX" -> Color.YELLOW
                        "USER" -> Color.MAGENTA  // test/user waypoints from assets/fake_waypoints.txt
                        else -> Color.LTGRAY
                    },
                    borderColor = Color.WHITE,
                    borderWidth = 6
                )
                mMap.addMarker(
                    MarkerOptions()
                        .position(LatLng(wp.lat, wp.lon))
                        .icon(markerFactory.createDotDescriptor(style))
                        .anchor(0.5f, 0.5f)
                        .zIndex(2f)
                        .visible(true)
                )?.let { flightPlanMarkers += it }
            }

            if (latLngList.isEmpty()) {
                latLngList.add(fromLatLng)
                waypointNames.add(leg.from.name)
            }
            latLngList.add(toLatLng)
            waypointNames.add(leg.to.name)
        }

        // Draw waypoint labels
        for (i in latLngList.indices) {
            val position = latLngList[i]
            val label = waypointNames.getOrNull(i) ?: "WP$i"
            val labelBitmap = createTextBitmap(label, Color.WHITE, Color.argb(180, 0, 0, 0))
            mMap.addMarker(
                MarkerOptions()
                    .position(position)
                    .icon(BitmapDescriptorFactory.fromBitmap(labelBitmap))
                    .anchor(-0.1f, 0.5f)
                    .zIndex(3f)
            )?.let { flightPlanMarkers += it }
        }

        // Draw runways at destination
        val destination = flightPlan.legs.lastOrNull()?.to?.name ?: return
        val runways = dbHelper.getRunwaysForAirport(destination)
        val extensionLengthNm = 5.0
        for (rwy in runways) {
            val end1LatLng = LatLng(rwy.end1.lat, rwy.end1.lon)
            val end2LatLng = LatLng(rwy.end2.lat, rwy.end2.lon)
            val ext2 = destinationPoint(end1LatLng, extensionLengthNm, rwy.end1.heading)
            val ext1 = destinationPoint(end2LatLng, extensionLengthNm, rwy.end2.heading)

            // Runway body
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end1LatLng, end2LatLng).color(Color.WHITE).width(20f)
                    .zIndex(3f)
            )
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end1LatLng, end2LatLng).color(Color.BLACK).width(10f)
                    .zIndex(3.1f)
            )
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end1LatLng, end2LatLng).color(Color.WHITE).width(5f)
                    .zIndex(3.2f)
            )

            // Extended centerlines
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end1LatLng, ext1).color(Color.WHITE).width(20f).zIndex(3f)
            )
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end1LatLng, ext1).color(Color.BLACK).width(10f)
                    .zIndex(3.1f)
            )
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end2LatLng, ext2).color(Color.WHITE).width(20f).zIndex(3f)
            )
            flightPlanPolylines += mMap.addPolyline(
                PolylineOptions().add(end2LatLng, ext2).color(Color.BLACK).width(10f)
                    .zIndex(3.1f)
            )

            // Runway end labels
            val offsetNm1 = when (rwy.end1.endId.lastOrNull()) {
                'L' -> 0.5; 'R' -> -0.5; 'C' -> 0.0; else -> 0.15
            }
            val offsetNm2 = when (rwy.end2.endId.lastOrNull()) {
                'L' -> 0.5; 'R' -> -0.5; 'C' -> 0.0; else -> 0.15
            }
            val labelPos1 =
                destinationPoint(ext1, offsetNm1, (rwy.end1.heading + 180 + 90) % 360)
            val labelPos2 =
                destinationPoint(ext2, offsetNm2, (rwy.end2.heading + 180 + 90) % 360)

            val labelBitmap1 = if (rwy.end1.rhtp == "Y") {
                createTextBitmap("${rwy.end1.endId} ⤵", Color.WHITE, Color.RED)
            } else {
                createTextBitmap(rwy.end1.endId, Color.WHITE, Color.BLACK)
            }
            val labelBitmap2 = if (rwy.end2.rhtp == "Y") {
                createTextBitmap("${rwy.end2.endId} ⤵", Color.WHITE, Color.RED)
            } else {
                createTextBitmap(rwy.end2.endId, Color.WHITE, Color.BLACK)
            }

            mMap.addMarker(
                MarkerOptions()
                    .position(labelPos1)
                    .icon(BitmapDescriptorFactory.fromBitmap(labelBitmap1))
                    .anchor(0.5f, 0.5f)
                    .flat(true)
                    .zIndex(6f)
            )?.let { flightPlanMarkers += it }
            mMap.addMarker(
                MarkerOptions()
                    .position(labelPos2)
                    .icon(BitmapDescriptorFactory.fromBitmap(labelBitmap2))
                    .anchor(0.5f, 0.5f)
                    .flat(true)
                    .zIndex(6f)
            )?.let { flightPlanMarkers += it }
        }

        // ✅ Adjust camera ONLY on initial activate — not on every leg-advance
        // redraw. Each newLatLngBounds triggers a full tile reload of the new
        // viewport, and replay-fitting on every advance both fights the user's
        // current pan/zoom AND queues tile work that contributed to OOMs.
        if (recenterCamera && latLngList.isNotEmpty()) {
            val boundsBuilder = LatLngBounds.builder()
            latLngList.forEach { boundsBuilder.include(it) }
            val bounds = boundsBuilder.build()
            val padding = 100
            mMap.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, padding))
        }

        // ✅ Show flight info
        val hasMultipleWaypoints = flightPlan.legs.size > 1
        binding.flightInfoLayout.visibility = View.VISIBLE
        binding.flightInfoLayout2.visibility =
            if (hasMultipleWaypoints) View.VISIBLE else View.GONE
        binding.flightInfoLayout.bringToFront()
        binding.flightInfoLayout.requestLayout()
    }
}

// Tile providers moved to: TileProviders.kt