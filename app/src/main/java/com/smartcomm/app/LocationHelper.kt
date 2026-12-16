package com.smartcomm.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object LocationHelper {
    private const val PREFS_LIVE = "smartcomm_live_location"

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun formatLocationSms(location: Location, isLive: Boolean, remainingMinutes: Int = 0): String {
        val lat = String.format(Locale.US, "%.6f", location.latitude)
        val lng = String.format(Locale.US, "%.6f", location.longitude)
        val mapUrl = "https://maps.google.com/?q=$lat,$lng"
        val acc = location.accuracy.toInt().coerceAtLeast(1)
        return if (isLive) {
            "🔴 Live Location (${remainingMinutes.coerceAtLeast(1)} min left)\n$mapUrl\nAccuracy: ~${acc}m"
        } else {
            "📍 Current Location\n$mapUrl\nAccuracy: ~${acc}m"
        }
    }

    @SuppressLint("MissingPermission")
    fun getBestLastKnownLocation(context: Context): Location? {
        if (!hasLocationPermission(context)) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        var best: Location? = null
        val providers = try {
            lm.getProviders(true)
        } catch (_: Exception) {
            emptyList()
        }
        for (provider in providers) {
            val loc = try {
                lm.getLastKnownLocation(provider)
            } catch (_: Exception) {
                null
            } ?: continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    fun fetchCurrentLocation(context: Context, onResult: (Location?) -> Unit) {
        if (!hasLocationPermission(context)) {
            Handler(Looper.getMainLooper()).post { onResult(null) }
            return
        }

        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm == null) {
                onResult(null)
                return@post
            }

            val cached = getBestLastKnownLocation(context)
            if (cached != null && (System.currentTimeMillis() - cached.time) < 90_000L) {
                onResult(cached)
                return@post
            }

            val provider = when {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> null
            }

            if (provider == null) {
                onResult(cached)
                return@post
            }

            val delivered = AtomicBoolean(false)
            fun finishOnce(loc: Location?) {
                if (delivered.compareAndSet(false, true)) {
                    onResult(loc ?: cached)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cancelSignal = CancellationSignal()
                mainHandler.postDelayed({
                    cancelSignal.cancel()
                    finishOnce(getBestLastKnownLocation(context))
                }, 6000L)

                try {
                    lm.getCurrentLocation(provider, cancelSignal, context.mainExecutor) { loc ->
                        finishOnce(loc)
                    }
                } catch (_: Exception) {
                    finishOnce(cached)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        try {
                            lm.removeUpdates(this)
                        } catch (_: Exception) {
                        }
                        finishOnce(location)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }

                mainHandler.postDelayed({
                    try {
                        lm.removeUpdates(listener)
                    } catch (_: Exception) {
                    }
                    finishOnce(getBestLastKnownLocation(context))
                }, 6000L)

                try {
                    lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                } catch (_: Exception) {
                    finishOnce(cached)
                }
            }
        }
    }

    fun startLiveLocation(
        context: Context,
        recipient: String,
        subId: Int,
        durationMinutes: Int,
        onStarted: (Boolean) -> Unit
    ) {
        fetchCurrentLocation(context) { loc ->
            if (loc == null) {
                onStarted(false)
                return@fetchCurrentLocation
            }
            val key = ContactAndCallStore.normalizeNumber(recipient)
            val endMs = System.currentTimeMillis() + (durationMinutes * 60_000L)
            context.getSharedPreferences(PREFS_LIVE, Context.MODE_PRIVATE)
                .edit()
                .putLong("end_$key", endMs)
                .putInt("sub_$key", subId)
                .putString("num_$key", recipient)
                .apply()

            val firstMsg = formatLocationSms(loc, isLive = true, remainingMinutes = durationMinutes)
            SmartRouter.sendMessage(context, recipient, firstMsg, null, null, null, subId)

            if (durationMinutes > 5) {
                scheduleNextLiveTick(context, recipient, subId)
            }
            onStarted(true)
        }
    }

    fun scheduleNextLiveTick(context: Context, recipient: String, subId: Int) {
        val key = ContactAndCallStore.normalizeNumber(recipient)
        val req = OneTimeWorkRequestBuilder<LiveLocationWorker>()
            .setInitialDelay(5, TimeUnit.MINUTES)
            .setInputData(workDataOf("recipient" to recipient, "sub_id" to subId))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "smartcomm_live_loc_$key",
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun stopLiveLocation(context: Context, recipient: String) {
        val key = ContactAndCallStore.normalizeNumber(recipient)
        context.getSharedPreferences(PREFS_LIVE, Context.MODE_PRIVATE)
            .edit()
            .remove("end_$key")
            .remove("sub_$key")
            .remove("num_$key")
            .apply()
        WorkManager.getInstance(context).cancelUniqueWork("smartcomm_live_loc_$key")
    }

    fun getLiveEndTime(context: Context, recipient: String): Long {
        val key = ContactAndCallStore.normalizeNumber(recipient)
        return context.getSharedPreferences(PREFS_LIVE, Context.MODE_PRIVATE)
            .getLong("end_$key", 0L)
    }

    fun isLiveLocationActive(context: Context, recipient: String): Boolean =
        getLiveEndTime(context, recipient) > System.currentTimeMillis()

    fun remainingLiveMinutes(context: Context, recipient: String): Int {
        val diff = getLiveEndTime(context, recipient) - System.currentTimeMillis()
        if (diff <= 0L) return 0
        return ((diff + 59_999L) / 60_000L).toInt()
    }
}

class LiveLocationWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val recipient = inputData.getString("recipient") ?: return Result.success()
        val subId = inputData.getInt("sub_id", -1)

        val endMs = LocationHelper.getLiveEndTime(applicationContext, recipient)
        val now = System.currentTimeMillis()
        if (endMs <= now) {
            LocationHelper.stopLiveLocation(applicationContext, recipient)
            return Result.success()
        }

        val locRef = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        LocationHelper.fetchCurrentLocation(applicationContext) { loc ->
            locRef.set(loc)
            latch.countDown()
        }
        try {
            latch.await(7, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }

        val loc = locRef.get() ?: LocationHelper.getBestLastKnownLocation(applicationContext)
        if (loc != null) {
            val minsLeft = LocationHelper.remainingLiveMinutes(applicationContext, recipient)
            val smsBody = LocationHelper.formatLocationSms(loc, isLive = true, remainingMinutes = minsLeft)
            SmartRouter.sendMessage(applicationContext, recipient, smsBody, null, null, null, subId)
        }

        if ((endMs - System.currentTimeMillis()) > 60_000L) {
            LocationHelper.scheduleNextLiveTick(applicationContext, recipient, subId)
        } else {
            LocationHelper.stopLiveLocation(applicationContext, recipient)
        }
        return Result.success()
    }
}