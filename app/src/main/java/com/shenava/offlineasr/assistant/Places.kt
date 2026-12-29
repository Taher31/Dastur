package com.shenava.offlineasr.assistant

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.shenava.offlineasr.R
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.util.concurrent.Executors

data class SavedPlace(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radius: Float = 150f,
    val lastTriggered: Long = 0L,
)

/** User-chosen places for the optional «وقتی رسیدم …» shopping reminder. Stored locally only. */
class PlaceStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("places", Context.MODE_PRIVATE)

    fun all(): List<SavedPlace> = runCatching {
        val array = JSONArray(prefs.getString("items", "[]"))
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            SavedPlace(
                o.getString("id"), o.getString("name"), o.getDouble("lat"), o.getDouble("lng"),
                o.optDouble("radius", 150.0).toFloat(), o.optLong("last", 0L),
            )
        }
    }.getOrDefault(emptyList())

    fun find(name: String): SavedPlace? {
        val wanted = normalize(name)
        return all().firstOrNull { normalize(it.name) == wanted }
    }

    fun save(place: SavedPlace) = write(all().filterNot { it.id == place.id } + place)

    fun remove(id: String) = write(all().filterNot { it.id == id })

    private fun write(list: List<SavedPlace>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().put("id", p.id).put("name", p.name).put("lat", p.lat).put("lng", p.lng)
                    .put("radius", p.radius.toDouble()).put("last", p.lastTriggered)
            )
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }
}

/** Optional geofencing through Play services; every failure has a manual shortcut fallback in the UI. */
object Geofences {
    const val ACTION = "dastur.GEOFENCE"
    const val MIN_RETRIGGER_MS = 30 * 60_000L

    fun hasLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBackground(context: Context): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun playServicesError(context: Context): String? {
        val code = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        return if (code == ConnectionResult.SUCCESS) null else "سرویس‌های گوگل پلی روی این گوشی در دسترس نیست (§$code)."
    }

    fun locationDisabled(context: Context): Boolean {
        val lm = context.getSystemService(LocationManager::class.java) ?: return true
        return !lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    fun pending(context: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
        context, id.hashCode(),
        Intent(context, GeofenceReceiver::class.java).setAction(ACTION).setData(Uri.parse("dastur://place/$id")),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun register(context: Context, place: SavedPlace, onResult: (String?) -> Unit) {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        val error = playServicesError(context)
            ?: (if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
                "اجازهٔ مکان داده نشده است."
            } else null)
            ?: (if (locationDisabled(context)) "سرویس مکان گوشی خاموش است." else null)
        if (error != null) {
            onResult(error)
            return
        }
        val fence = Geofence.Builder()
            .setRequestId(place.id)
            .setCircularRegion(place.lat, place.lng, place.radius)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .setNotificationResponsiveness(60_000)
            .build()
        val request = GeofencingRequest.Builder()
            .setInitialTrigger(if (Build.VERSION.SDK_INT >= 29) GeofencingRequest.INITIAL_TRIGGER_ENTER else 0)
            .addGeofence(fence)
            .build()
        LocationServices.getGeofencingClient(context).addGeofences(request, pending(context, place.id))
            .addOnSuccessListener { onResult(null) }
            .addOnFailureListener { e -> onResult(errorText(e)) }
    }

    fun remove(context: Context, id: String) {
        runCatching { LocationServices.getGeofencingClient(context).removeGeofences(pending(context, id)) }
    }

    private fun errorText(e: Exception): String {
        val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
        return when (code) {
            GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE -> "سرویس مکان در دسترس نیست."
            GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES -> "تعداد محدوده‌های مکانی خیلی زیاد است."
            else -> e.localizedMessage ?: "ثبت محدودهٔ مکانی ممکن نشد."
        }
    }
}

/** Entry trigger: opens the shopping list notification once per visit if the list is not empty. */
class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Geofences.ACTION) return
        val event = runCatching { GeofencingEvent.fromIntent(intent) }.getOrNull() ?: return
        if (event.hasError() || event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_ENTER) return
        val ids = event.triggeringGeofences?.map { it.requestId } ?: return
        val pending = goAsync()
        worker.execute {
            try {
                val app = context.applicationContext
                val store = PlaceStore(app)
                val now = System.currentTimeMillis()
                for (id in ids) {
                    val place = store.all().firstOrNull { it.id == id } ?: continue
                    if (now - place.lastTriggered < Geofences.MIN_RETRIGGER_MS) continue
                    val open = Organizer.get(app).entries(ListKind.SHOPPING)
                    if (open.isEmpty() || open.all { it.due != null && it.due.isBefore(LocalDateTime.now()) }) continue
                    // Mark before posting so a duplicated broadcast cannot notify twice.
                    store.save(place.copy(lastTriggered = now))
                    notifyShopping(app, place)
                }
            } finally {
                pending.finish()
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun notifyShopping(context: Context, place: SavedPlace) {
        if (!Organizer.notificationsEnabled(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "یادآوری خرید", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 77,
            Intent(context, AssistantActivity::class.java)
                .putExtra("list", ListKind.SHOPPING.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val note = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("لیست خرید")
            .setContentText("به «${place.name}» رسیدی؛ لیست خرید باز است.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        runCatching { manager.notify("place", place.id.hashCode(), note) }
    }

    private companion object {
        const val CHANNEL = "places"
        val worker = Executors.newSingleThreadExecutor()
    }
}
