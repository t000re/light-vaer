package io.github.t000re.vaer

import android.Manifest
import com.thelightphone.sdk.callRemoteServiceMethod
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
import com.thelightphone.sdk.shared.getOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
data class Coordinates(val latitude: Double, val longitude: Double)

/**
 * Location comes from LightOS, not Android's location services: hold a short lease so
 * LightOS turns GPS on, poll its cached fix, and release the lease as soon as we have one.
 */
object DeviceLocation {
    const val PERMISSION = Manifest.permission.ACCESS_FINE_LOCATION

    suspend fun hasPermission(): Boolean =
        checkPermission(PERMISSION).asKotlinResult
            .map { it.permissionResult == LightServiceMethod.GetPermission.Result.Granted }
            .getOrDefault(false)

    /** One GPS fix, or null if none arrives within [timeout]. */
    suspend fun currentFix(timeout: Duration = 20.seconds): Coordinates? = coroutineScope {
        val lease = launch {
            while (isActive) {
                callRemoteServiceMethod(LightServiceMethod.RequestLocationUpdates, Unit)
                delay(20.seconds) // renew well before the ~30 s lease lapses
            }
        }
        try {
            withTimeoutOrNull(timeout) {
                var fix: Coordinates? = null
                while (fix == null) {
                    fix = cached()
                    if (fix == null) delay(1.seconds)
                }
                fix
            }
        } finally {
            lease.cancel()
            withContext(NonCancellable) {
                callRemoteServiceMethod(LightServiceMethod.ReleaseLocationUpdates, Unit)
            }
        }
    }

    /** The location set on the Light dashboard, if any. */
    suspend fun dashboardDefault(): Coordinates? {
        val response = callRemoteServiceMethod(LightServiceMethod.GetDefaultLocation, Unit).getOrNull()
        val lat = response?.latitude ?: return null
        val lon = response.longitude ?: return null
        return Coordinates(lat, lon)
    }

    private suspend fun cached(): Coordinates? {
        val current = callRemoteServiceMethod(LightServiceMethod.GetCurrentLocation, Unit).getOrNull()
        val lat = current?.latitude ?: return null
        val lon = current.longitude ?: return null
        return Coordinates(lat, lon)
    }
}
