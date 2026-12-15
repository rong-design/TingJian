package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.os.SystemClock
import cn.anran.aiassistant.direct.domain.PlaceCache
import cn.anran.aiassistant.direct.domain.PlaceNames
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object SystemPlaces {
    const val AUTOMATIC = "place_auto_name"
    private val cache = PlaceCache()
    private val revision = AtomicLong()
    private val executor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2))
        .apply { allowCoreThreadTimeOut(true) }

    fun version() = revision.get()
    @Synchronized fun invalidate() {
        revision.incrementAndGet()
        cache.clear()
    }

    private fun name(rows: List<Address>?): String? = rows?.firstNotNullOfOrNull { row ->
        PlaceNames.shortName(PlaceNames.AddressParts(
            row.locality, row.subLocality ?: row.subAdminArea, row.thoroughfare, row.subThoroughfare,
            row.featureName, if (row.maxAddressLineIndex >= 0) row.getAddressLine(0) else null,
            row.countryName, row.adminArea,
        ))
    }

    /** A manual lookup is an explicit request for this saved cell. It never starts GPS. */
    suspend fun lookup(app: Context, generation: Long, cell: String, manual: Boolean = false,
                       valid: () -> Boolean): String? {
        val (lat, lon) = PlaceNames.coordinates(cell) ?: return null
        val caller = currentCoroutineContext()
        val revisionAtStart = version()
        val epoch = OperationGate.epoch.get()
        val prefs = app.getSharedPreferences("settings",0)
        fun active() = caller.isActive && revisionAtStart == revision.get() && epoch == OperationGate.epoch.get() &&
            !OperationGate.busy && prefs.getLong("generation",0) == generation &&
            (manual || (prefs.getBoolean(AUTOMATIC,true) && SessionLocation.wanted(app)))
        // valid() may wait on SQLite. Recheck the inexpensive revocation guards after that wait.
        fun allowed() = active() && valid() && active()
        if (!allowed()) return null
        if (!manual) cache.read(generation,cell,SystemClock.elapsedRealtime())?.let { return it.label }
        val reply = CompletableDeferred<String?>()
        // Limit even legacy blocking calls. A timed-out request must not start later from the queue.
        val call = try {
            executor.submit {
                try {
                    if (!reply.isActive || !Geocoder.isPresent()) {
                        reply.complete(null)
                        return@submit
                    }
                    val geocoder = Geocoder(app, Locale.SIMPLIFIED_CHINESE)
                    if (!reply.isActive || !allowed() || !reply.isActive) {
                        reply.complete(null)
                        return@submit
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        geocoder.getFromLocation(lat,lon,3,object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (reply.isActive) reply.complete(runCatching { name(addresses) }.getOrNull())
                            }
                            override fun onError(errorMessage: String?) { reply.complete(null) }
                        })
                    } else {
                        @Suppress("DEPRECATION")
                        reply.complete(name(geocoder.getFromLocation(lat,lon,3)))
                    }
                } catch (_: Exception) { reply.complete(null) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { return null }
        val label = try {
            withTimeoutOrNull(15_000L) { reply.await() }
        } finally {
            reply.cancel()
            call.cancel(true)
        }
        if (!allowed()) return null
        if (!manual) synchronized(this) {
            if (!active()) return null
            cache.put(generation,cell,label,SystemClock.elapsedRealtime())
        }
        return label
    }
}
