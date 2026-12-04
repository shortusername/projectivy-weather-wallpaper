package tv.projectivy.plugin.wallpaperprovider.weather

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Real cloud imagery from NOAA's GOES satellites, plus EUMETSAT's Meteosat
 * for Europe, Africa and the Middle East (see METEOSAT_WMS_URL below). The
 * NOAA part is public domain, keyless — a
 * US government work, same legal footing as the NWS alerts and NOAA K-index
 * already used elsewhere in the plugin.
 *
 * Verified live before building this: both endpoints return real, decodable
 * JPEGs, not placeholder tiles — checked pixel content directly rather than
 * trusting the HTTP status, after an EUMETSAT endpoint that returned 200 with
 * a solid-white blank image turned out to need registration this plugin
 * doesn't have.
 *
 * This is deliberately scoped to what two keyless, confirmed-working images
 * can honestly cover, using the same pattern as other regional-limited
 * features (NWS alerts US-only, pollen Europe-only): a close-up crop for the
 * continental US, a whole-hemisphere "Earth from space" view for anywhere
 * else within either satellite's usable disk, and a plain "not available
 * here" for the gap between them — currently the Middle East through China
 * and Southeast Asia, where neither GOES satellite has a usable view.
 *
 * No attempt is made to crop the full-disk image to the user's specific
 * location. Precisely reprojecting a point onto a geostationary full-disk
 * image needs the actual GOES fixed-grid projection formula, is easy to get
 * subtly wrong, and the failure mode — quietly showing the wrong part of the
 * planet — is much worse than the honest "here's Earth from the nearest
 * weather satellite" framing used instead.
 */
object SatelliteClient {

    private const val TAG = "SatelliteClient"
    private const val TIMEOUT_MS = 15_000

    // Real subpoints (degrees longitude) for the two operational GOES
    // satellites, and the +/-81 degree half-angle NOAA documents as the
    // usable full-disk extent before limb distortion becomes severe.
    private const val GOES_EAST_SUBPOINT = -75.2
    private const val GOES_WEST_SUBPOINT = -137.2
    private const val USABLE_HALF_ANGLE = 81.0

    private const val CONUS_URL =
        "https://cdn.star.nesdis.noaa.gov/GOES19/ABI/CONUS/GEOCOLOR/1250x750.jpg"
    private const val GOES_EAST_FULL_DISK_URL =
        "https://cdn.star.nesdis.noaa.gov/GOES19/ABI/FD/GEOCOLOR/678x678.jpg"
    private const val GOES_WEST_FULL_DISK_URL =
        "https://cdn.star.nesdis.noaa.gov/GOES18/ABI/FD/GEOCOLOR/678x678.jpg"

    // EUMETSAT's public WMS (view.eumetsat.int) serves Meteosat Third
    // Generation full-disk GeoColour without a key. Unlike the NOAA CDN it is
    // a map service, so it is asked for a window centred on the user's
    // location in Web Mercator, at the output aspect ratio, instead of a fixed
    // picture of the whole disk. Verified live: real cloud imagery, day and
    // night, not a blank tile.
    private const val METEOSAT_SUBPOINT = 0.0
    private const val METEOSAT_HALF_ANGLE = 60.0
    private const val METEOSAT_MAX_LAT = 65.0
    private const val METEOSAT_WMS_URL =
        "https://view.eumetsat.int/geoserver/ows?service=WMS&request=GetMap" +
            "&version=1.3.0&layers=mtg_fd:rgb_geocolour&styles=&format=image/jpeg" +
            "&crs=EPSG:3857"
    // Half-width of the window on the ground, in metres (about 3300 km across).
    private const val METEOSAT_HALF_WIDTH_M = 1_650_000.0
    private const val EARTH_RADIUS_M = 6_378_137.0
    private const val METEOSAT_MAX_W = 1920
    private const val METEOSAT_MAX_H = 1080

    /** A source image: where to get it, how to credit it, and whether the
     *  provider's baked-in caption band has to be trimmed off the bottom. */
    private data class Source(val url: String, val credit: String, val trimCaption: Boolean)

    private fun meteosatSource(lat: Double, lon: Double, width: Int, height: Int): Source {
        val scale = minOf(
            1.0, METEOSAT_MAX_W.toDouble() / width, METEOSAT_MAX_H.toDouble() / height
        )
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        val latRad = Math.toRadians(lat)
        val cx = EARTH_RADIUS_M * Math.toRadians(normalize(lon))
        val cy = EARTH_RADIUS_M * kotlin.math.ln(kotlin.math.tan(Math.PI / 4 + latRad / 2))
        // Mercator stretches distances by 1/cos(lat); compensate so the window
        // covers the same ground whatever the latitude.
        val halfW = METEOSAT_HALF_WIDTH_M / kotlin.math.cos(latRad)
        val halfH = halfW * h / w
        val bbox = listOf(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            .joinToString(",") { it.toLong().toString() }
        return Source(
            "$METEOSAT_WMS_URL&bbox=$bbox&width=$w&height=$h",
            "Satellite: EUMETSAT Meteosat",
            trimCaption = false
        )
    }

    private fun normalize(lon: Double): Double {
        var l = lon
        while (l > 180) l -= 360
        while (l < -180) l += 360
        return l
    }

    /** Angular distance between two longitudes, shortest way round, 0-180. */
    private fun angularDistance(a: Double, b: Double): Double {
        val d = kotlin.math.abs(normalize(a) - normalize(b))
        return if (d > 180) 360 - d else d
    }

    private fun isConus(lat: Double, lon: Double) =
        lat in 24.0..50.0 && lon in -125.0..-66.0

    /**
     * Which image to use for this location, or null if it falls in the gap
     * between the two satellites' usable disks.
     */
    private fun pickSource(lat: Double, lon: Double, width: Int, height: Int): Source? {
        if (isConus(lat, lon)) {
            return Source(CONUS_URL, "Satellite: NOAA GOES-East (CONUS)", true)
        }
        val eastDist = angularDistance(lon, GOES_EAST_SUBPOINT)
        val westDist = angularDistance(lon, GOES_WEST_SUBPOINT)
        // Europe, Africa and the Middle East: Meteosat sees them far better
        // than the edge of GOES-East's disk, which is all western Europe got
        // before (and eastern France and beyond got nothing at all).
        val meteosatDist = angularDistance(lon, METEOSAT_SUBPOINT)
        if (meteosatDist <= METEOSAT_HALF_ANGLE && meteosatDist < eastDist &&
            kotlin.math.abs(lat) <= METEOSAT_MAX_LAT
        ) {
            return meteosatSource(lat, lon, width, height)
        }
        return when {
            eastDist <= USABLE_HALF_ANGLE && eastDist <= westDist ->
                Source(GOES_EAST_FULL_DISK_URL, "Satellite: NOAA GOES-East (full disk)", true)
            westDist <= USABLE_HALF_ANGLE ->
                Source(GOES_WEST_FULL_DISK_URL, "Satellite: NOAA GOES-West (full disk)", true)
            else -> null
        }
    }

    /** True when a satellite view is available for this location at all. */
    fun isAvailable(lat: Double, lon: Double): Boolean =
        pickSource(lat, lon, METEOSAT_MAX_W, METEOSAT_MAX_H) != null

    /**
     * Fetches the appropriate image, scaled to fit width x height. Null on any
     * failure or when the location falls in the uncovered gap — callers should
     * fall back to the default background in either case.
     */
    fun fetch(lat: Double, lon: Double, width: Int, height: Int): Pair<Bitmap, String>? {
        val source = pickSource(lat, lon, width, height) ?: return null
        val url = source.url
        val credit = source.credit
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "ProjectivyWeatherWallpaper")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "HTTP ${conn.responseCode} for $url")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Log.w(TAG, "Decode failed for $url — not a valid image")
                return null
            }
            val sample = maxOf(
                1, minOf(bounds.outWidth / width, bounds.outHeight / height)
            )
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return null

            // NOAA bakes its own credit and timestamp into the image itself —
            // a solid caption band across the bottom, measured at roughly
            // 20-30px tall at native resolution on both endpoints used here.
            // Cropped before scaling (so the crop stays proportionally correct
            // regardless of output size) since our own on-screen attribution
            // already credits NOAA, and their caption sitting right where our
            // own attribution line and the launcher's app row also live would
            // otherwise double up.
            // Only NOAA's images carry that band; the EUMETSAT map does not.
            val captionPx = if (source.trimCaption) {
                (decoded.height * 32 / 678).coerceAtLeast(20)
            } else 0
            val trimmedHeight = (decoded.height - captionPx).coerceAtLeast(1)
            val trimmed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, trimmedHeight)
            if (trimmed !== decoded) decoded.recycle()

            val scaled = Bitmap.createScaledBitmap(trimmed, width, height, true)
            if (scaled !== trimmed) trimmed.recycle()
            scaled to credit
        } catch (t: Throwable) {
            Log.w(TAG, "Satellite fetch failed: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}
