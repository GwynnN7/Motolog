package com.gwynn7.motolog.rides.tracking

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gwynn7.motolog.Database.MotorcycleDatabase
import com.gwynn7.motolog.LocaleHelper
import com.gwynn7.motolog.MainActivity
import com.gwynn7.motolog.R
import com.gwynn7.motolog.rides.data.Ride
import com.gwynn7.motolog.rides.data.RidePoint
import com.gwynn7.motolog.rides.data.RideRepository
import com.gwynn7.motolog.rides.ui.rideDistance
import com.gwynn7.motolog.rides.ui.rideDuration
import com.gwynn7.motolog.rides.ui.rideSpeed
import com.gwynn7.motolog.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.milliseconds

enum class RecordingPhase { IDLE, SEARCHING_GPS, GPS_READY, CALIBRATING, RECORDING, PAUSED }

data class RecorderStatus(val rideId: String? = null, val running: Boolean = false,
    val speed: Float = 0f, val error: String? = null,
    val phase: RecordingPhase = RecordingPhase.IDLE, val accuracyMeters: Float? = null,
    val leanDegrees: Int? = null, val calibrationSeconds: Int = 0, val leanEnabled: Boolean = true,
    val elapsedMillis: Long = 0)

/** Starts only from a visible screen after permission is granted. No background-location grant. */
class RideRecorderService : Service(), LocationListener, SensorEventListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val repository by lazy { RideRepository(MotorcycleDatabase.getDatabase(this)) }
    private val locations by lazy { getSystemService(LocationManager::class.java) }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var current: Ride? = null
    private var previous: Location? = null
    private var durationBase = 0L
    private var resumedAt = 0L
    private var chronometerBaseWallTime = 0L
    private var lean = LeanEstimator()
    private var leanDegrees: Int? = null
    private var acceleration: Float? = null
    private var sensorSpeed = 0f
    private var phase = RecordingPhase.IDLE
    private var preparedBikeId = -1
    private var preparedBikeName: String? = null
    private var preparationFix: Location? = null
    private var calibrationStarted = 0L
    private var lastCheckpoint = 0L
    private var leanEnabled = true
    private var acceptingLocations = false
    private var locationGeneration = 0
    private var gpsDisabled = false
    private var isForeground = false
    private var stopping = false
    private var lastStartId = -1
    private var lastNotificationAt = 0L
    private var lastNotificationSignature: String? = null

    private data class BuiltNotification(val notification: Notification, val signature: String)

    private sealed interface Command {
        data class Action(val action: String?, val bikeId: Int) : Command
        data class Fix(val location: Location, val generation: Int, val acceleration: Float?, val lean: Int?) : Command
        data object Tick : Command
        data object GpsDisabled : Command
        data object GpsEnabled : Command
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.onAttach(base))
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL,
            getString(R.string.ride_recording_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.ride_recording_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notifications.createNotificationChannel(channel)
        scope.launch {
            for (command in commands) {
                if (stopping && command !is Command.Action) continue
                try {
                    when (command) {
                        is Command.Action -> handleAction(command)
                        is Command.Fix -> record(command)
                        Command.Tick -> tick()
                        Command.GpsDisabled -> {
                            gpsDisabled = true
                            preparationFix = null
                            sensorSpeed = 0f
                            if (phase in listOf(RecordingPhase.GPS_READY, RecordingPhase.CALIBRATING))
                                phase = RecordingPhase.SEARCHING_GPS
                            if (acceptingLocations) {
                                publish()
                                updateNotification(force = true)
                            }
                        }
                        Command.GpsEnabled -> {
                            gpsDisabled = false
                            if (phase != RecordingPhase.IDLE) {
                                publish()
                                updateNotification(force = true)
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    stopServiceCleanly(RecorderStatus(current?.id, error = getString(R.string.ride_recording_error)))
                }
            }
        }
        scope.launch {
            while (true) {
                delay(250.milliseconds)
                if (!stopping && phase != RecordingPhase.IDLE) commands.trySend(Command.Tick)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        if (action == null) {
            if (!isForeground) stopServiceCleanly(RecorderStatus())
            return START_NOT_STICKY
        }
        val fromNotification = intent.getBooleanExtra(FROM_NOTIFICATION, false)
        val isStopAction = action == FINISH || action == CANCEL_PREPARATION

        // Stop actions never require location permission or a new foreground promotion.
        if (isStopAction) {
            commands.trySend(Command.Action(action, intent.getIntExtra(BIKE_ID, -1)))
            return START_NOT_STICKY
        }

        if (!hasLocationPermission(this)) {
            if (isForeground && current != null) {
                mutableStatus.value = buildStatus(error = getString(R.string.ride_location_required))
                updateNotification(force = true)
            } else {
                stopServiceCleanly(RecorderStatus(current?.id, error = getString(R.string.ride_location_required)))
            }
            return START_NOT_STICKY
        }

        val mustStartForeground = !isForeground || (!fromNotification && (action == PREPARE || action == RESUME))
        if (mustStartForeground) {
            try {
                if (!isForeground && action == PREPARE && phase == RecordingPhase.IDLE) {
                    phase = RecordingPhase.SEARCHING_GPS
                }
                val built = buildNotification()
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, built.notification,
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
                )
                isForeground = true
                stopping = false
                lastNotificationAt = SystemClock.elapsedRealtime()
                lastNotificationSignature = built.signature
            } catch (_: SecurityException) {
                stopServiceCleanly(RecorderStatus(current?.id, error = getString(R.string.ride_location_required)))
                return START_NOT_STICKY
            } catch (_: RuntimeException) {
                // The app may lose foreground eligibility between the visible tap and service startup.
                stopServiceCleanly(RecorderStatus(current?.id, error = getString(R.string.ride_recording_error)))
                return START_NOT_STICKY
            }
        }

        mutableStatus.value = mutableStatus.value.copy(running = true, error = null)
        commands.trySend(Command.Action(action, intent.getIntExtra(BIKE_ID, -1)))
        // After process death, offer explicit recovery instead of silently restarting location access.
        return START_NOT_STICKY
    }

    private suspend fun handleAction(command: Command.Action) {
        if (stopping) return
        when (command.action) {
            PREPARE -> {
                check(current == null && repository.getActiveRide() == null)
                preparedBikeId = command.bikeId
                preparedBikeName = loadBikeName(command.bikeId)
                preparationFix = null
                gpsDisabled = !locations.isProviderEnabled(LocationManager.GPS_PROVIDER)
                lean = LeanEstimator()
                leanDegrees = null
                phase = RecordingPhase.SEARCHING_GPS
                startInputs(preparing = true)
                publish()
                updateNotification(force = true)
            }
            BEGIN, BEGIN_WITHOUT_LEAN -> {
                if (phase != RecordingPhase.GPS_READY || !gpsReady()) return
                if (command.action == BEGIN && leanEnabled) {
                    lean = LeanEstimator()
                    calibrationStarted = SystemClock.elapsedRealtime()
                    phase = RecordingPhase.CALIBRATING
                    publish()
                    updateNotification(force = true)
                } else {
                    leanEnabled = false
                    beginPreparedRide()
                }
            }
            CANCEL_PREPARATION -> {
                if (current == null) {
                    stopServiceCleanly(RecorderStatus())
                } else {
                    // Back can arrive while the final calibration tick is committing the new ride.
                    checkpoint()
                    stopInputs()
                    current = current?.copy(state = Ride.PAUSED)
                    current?.let { repository.checkpoint(it) }
                    phase = RecordingPhase.PAUSED
                    publish()
                    updateNotification(force = true)
                }
            }
            RESUME -> {
                if (current?.state == Ride.RECORDING && acceptingLocations) return
                val saved = current ?: repository.getActiveRide()
                if (saved == null) {
                    stopServiceCleanly(RecorderStatus())
                    return
                }
                current = saved
                if (!locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    gpsDisabled = true
                    phase = RecordingPhase.PAUSED
                    mutableStatus.value = buildStatus(error = getString(R.string.ride_gps_disabled))
                    updateNotification(force = true)
                    return
                }
                val resumed = saved.copy(state = Ride.RECORDING, segment = saved.segment + 1)
                durationBase = resumed.durationMillis
                resumedAt = SystemClock.elapsedRealtime()
                chronometerBaseWallTime = System.currentTimeMillis() - durationBase
                previous = null
                lean = LeanEstimator()
                leanDegrees = null
                acceleration = null
                gpsDisabled = false
                startInputs()
                current = resumed
                repository.checkpoint(resumed)
                phase = RecordingPhase.RECORDING
                publish()
                updateNotification(force = true)
            }
            PAUSE -> {
                if (current == null) {
                    stopServiceCleanly(RecorderStatus())
                    return
                }
                checkpoint()
                stopInputs()
                current = current?.copy(state = Ride.PAUSED)
                current?.let { repository.checkpoint(it) }
                phase = RecordingPhase.PAUSED
                publish()
                updateNotification(force = true)
            }
            FINISH -> {
                checkpoint()
                stopInputs()
                val ride = current ?: repository.getActiveRide()
                ride?.let { repository.finish(it.id) }
                stopServiceCleanly(RecorderStatus(ride?.id))
            }
        }
    }

    private suspend fun loadBikeName(bikeId: Int): String? {
        if (bikeId < 0) return null
        val bike = MotorcycleDatabase.getDatabase(this).motorcycleDao().findMotorcycle(bikeId) ?: return null
        return bike.alias.ifBlank { "${bike.manufacturer} ${bike.model}" }
    }

    private fun gpsReady(): Boolean {
        val fix = preparationFix ?: return false
        return GpsReadiness.isReady(fix.accuracy, (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1e9)
    }

    private suspend fun beginPreparedRide() {
        if (!gpsReady()) {
            phase = RecordingPhase.SEARCHING_GPS
            publish()
            updateNotification(force = true)
            return
        }
        current = repository.start(preparedBikeId, AppSettings(this).distanceUnit())
        AppSettings(this).selectBike(preparedBikeId)
        durationBase = 0
        resumedAt = SystemClock.elapsedRealtime()
        chronometerBaseWallTime = System.currentTimeMillis()
        lastCheckpoint = resumedAt
        previous = null
        gpsDisabled = false
        phase = RecordingPhase.RECORDING
        locations.removeUpdates(this)
        locationGeneration++
        @Suppress("MissingPermission")
        locations.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, AppSettings(this).tracking.first().intervalMillis,
            0f, this, Looper.getMainLooper()
        )
        // Preparation/calibration locations never contribute to the recorded distance.
        publish()
        updateNotification(force = true)
    }

    private suspend fun tick() {
        if (stopping) return
        val now = SystemClock.elapsedRealtime()
        if (phase == RecordingPhase.CALIBRATING) {
            if (now - calibrationStarted >= CALIBRATION_MS) {
                lean.finishCalibration()
                beginPreparedRide()
            } else {
                publish()
                updateNotification()
            }
        } else if (phase == RecordingPhase.RECORDING) {
            publish()
            updateNotification()
        } else if (phase == RecordingPhase.GPS_READY && !gpsReady()) {
            phase = RecordingPhase.SEARCHING_GPS
            publish()
            updateNotification(force = true)
        }
        if (now - lastCheckpoint >= 5000) {
            lastCheckpoint = now
            checkpoint()
        }
    }

    private fun currentElapsedMillis(): Long =
        if (phase == RecordingPhase.RECORDING) durationBase + SystemClock.elapsedRealtime() - resumedAt
        else current?.durationMillis ?: 0L

    private fun calibrationSecondsRemaining(): Int =
        if (phase == RecordingPhase.CALIBRATING)
            ((CALIBRATION_MS - (SystemClock.elapsedRealtime() - calibrationStarted)).coerceAtLeast(0) / 1000 + 1).toInt()
        else 0

    private fun buildStatus(error: String? = null) = RecorderStatus(
        rideId = current?.id,
        running = !stopping,
        speed = sensorSpeed,
        error = error,
        phase = phase,
        accuracyMeters = preparationFix?.accuracy,
        leanDegrees = leanDegrees,
        calibrationSeconds = calibrationSecondsRemaining(),
        leanEnabled = leanEnabled,
        elapsedMillis = currentElapsedMillis()
    )

    private fun publish() {
        mutableStatus.value = buildStatus()
    }

    private suspend fun startInputs(preparing: Boolean = false) {
        check(hasLocationPermission(this))
        check(locations.isProviderEnabled(LocationManager.GPS_PROVIDER))
        val settings = AppSettings(this).tracking.first()
        leanEnabled = settings.leanEnabled && sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) != null &&
            sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null
        locationGeneration++
        acceptingLocations = true
        @Suppress("MissingPermission")
        locations.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, if (preparing) 1000L else settings.intervalMillis,
            0f, this, Looper.getMainLooper()
        )
        sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (leanEnabled) sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun stopInputs() {
        acceptingLocations = false
        locationGeneration++
        locations.removeUpdates(this)
        sensors.unregisterListener(this)
        previous = null
        sensorSpeed = 0f
    }

    override fun onLocationChanged(location: Location) {
        if (acceptingLocations && !stopping) commands.trySend(Command.Fix(Location(location), locationGeneration, acceleration, leanDegrees))
    }

    // Implement these explicitly for Android 9/10, where LocationListener has no default bodies.
    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER && !stopping) commands.trySend(Command.GpsDisabled)
    }
    override fun onProviderEnabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER && !stopping) commands.trySend(Command.GpsEnabled)
    }
    @Deprecated("Deprecated in the platform")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private suspend fun record(fix: Command.Fix) {
        if (stopping || !acceptingLocations || fix.generation != locationGeneration) return
        val location = fix.location
        val wasGpsDisabled = gpsDisabled
        gpsDisabled = false
        if (phase in listOf(RecordingPhase.SEARCHING_GPS, RecordingPhase.GPS_READY, RecordingPhase.CALIBRATING)) {
            if (location.hasAccuracy()) preparationFix = location
            val previousPhase = phase
            if (phase != RecordingPhase.CALIBRATING) phase = if (gpsReady()) RecordingPhase.GPS_READY else RecordingPhase.SEARCHING_GPS
            publish()
            updateNotification(force = phase != previousPhase || wasGpsDisabled)
            return
        }
        val ride = current ?: return
        if (ride.state != Ride.RECORDING) return
        val age = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1e9
        if (!location.hasAccuracy() || !LocationFilter.isUsable(location.accuracy, age)) return
        if (!location.latitude.isFinite() || !location.longitude.isFinite()) return
        val speed = if (location.hasSpeed() && location.speed.isFinite()) location.speed.coerceAtLeast(0f) else 0f
        val last = previous
        val seconds = last?.let { (location.elapsedRealtimeNanos - it.elapsedRealtimeNanos) / 1e9 }
        if (seconds != null && seconds <= 0) return
        val delta = last?.let { LocationFilter.segmentDistance(it.distanceTo(location).toDouble(), seconds!!, location.accuracy, speed) }
        // Split the line after GPS gaps or jumps; do not add the unknown distance.
        val segment = if (last != null && delta == null) ride.segment + 1 else ride.segment
        current = ride.copy(distanceMeters = ride.distanceMeters + (delta ?: 0.0),
            durationMillis = durationBase + SystemClock.elapsedRealtime() - resumedAt, segment = segment)
        val point = RidePoint(rideId = ride.id, recordedAt = location.time, latitude = location.latitude,
            longitude = location.longitude, accuracyMeters = location.accuracy,
            altitudeMeters = location.altitude.takeIf { location.hasAltitude() && it.isFinite() },
            speedMetersPerSecond = speed, acceleration = fix.acceleration, leanDegrees = fix.lean, segment = segment)
        repository.checkpoint(current!!, point)
        previous = location
        sensorSpeed = speed
        preparationFix = location
        publish()
        updateNotification(force = wasGpsDisabled)
    }

    private suspend fun checkpoint() {
        val ride = current ?: return
        if (ride.state != Ride.RECORDING) return
        current = ride.copy(durationMillis = durationBase + SystemClock.elapsedRealtime() - resumedAt)
        repository.checkpoint(current!!)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val calibrating = phase == RecordingPhase.CALIBRATING || (phase == RecordingPhase.RECORDING && sensorSpeed < 4.2f)
        if (!leanEnabled && event.sensor.type == Sensor.TYPE_GRAVITY) return
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                acceleration = sqrt(event.values.take(3).sumOf { (it * it).toDouble() }).toFloat().takeIf { it.isFinite() }
                lean.acceleration(event.values, calibrating &&
                    (phase != RecordingPhase.CALIBRATING || SystemClock.elapsedRealtime() - calibrationStarted >= 2500))
            }
            Sensor.TYPE_GRAVITY -> {
                leanDegrees = lean.gravity(event.values, calibrating)
                // Limit dashboard updates to the timer/location cadence, not the sensor sample rate.
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onBind(intent: Intent?): IBinder? = null

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, RideRecorderService::class.java)
            .setAction(action)
            .putExtra(FROM_NOTIFICATION, true)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateNotification(force: Boolean = false) {
        if (stopping || !isForeground) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationAt < NOTIFICATION_UPDATE_INTERVAL_MS) return
        val built = buildNotification()
        if (!force && built.signature == lastNotificationSignature) return
        lastNotificationAt = now
        lastNotificationSignature = built.signature
        notifications.notify(NOTIFICATION_ID, built.notification)
    }

    private fun buildNotification(): BuiltNotification {
        val openIntent = Intent(this, MainActivity::class.java)
            .putExtra(OPEN_RECORDER, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(
            this, REQUEST_OPEN, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val ride = current
        val bikeName = ride?.motorcycleName ?: preparedBikeName
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (!bikeName.isNullOrBlank()) {
            builder.setSubText(bikeName)
        }

        val signatureParts = mutableListOf(phase.name, bikeName.orEmpty(), gpsDisabled.toString())

        when (phase) {
            RecordingPhase.SEARCHING_GPS, RecordingPhase.IDLE -> {
                val accuracy = preparationFix?.accuracy?.toInt()
                val title = getString(R.string.ride_preparing)
                val text = when {
                    gpsDisabled -> getString(R.string.ride_notification_gps_lost_detail)
                    accuracy != null -> getString(R.string.ride_notification_gps_searching_accuracy, accuracy)
                    else -> getString(R.string.ride_waiting_gps)
                }
                builder.setSmallIcon(R.drawable.ic_route)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                if (!gpsDisabled) {
                    builder.setProgress(0, 0, true)
                }
                builder.addAction(
                    R.drawable.ic_close,
                    getString(R.string.ride_notification_cancel),
                    serviceActionPendingIntent(CANCEL_PREPARATION, REQUEST_CANCEL)
                )
                signatureParts += listOf(title, text)
            }

            RecordingPhase.GPS_READY -> {
                val accuracy = preparationFix?.accuracy?.toInt()
                val title = getString(R.string.ride_notification_gps_ready_title)
                val text = if (accuracy != null) {
                    getString(R.string.ride_notification_gps_ready_text, accuracy)
                } else {
                    getString(R.string.ride_notification_gps_ready_short)
                }
                builder.setSmallIcon(R.drawable.ic_route)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                    .addAction(
                        R.drawable.ic_close,
                        getString(R.string.ride_notification_cancel),
                        serviceActionPendingIntent(CANCEL_PREPARATION, REQUEST_CANCEL)
                    )
                signatureParts += listOf(title, text)
            }

            RecordingPhase.CALIBRATING -> {
                val remaining = calibrationSecondsRemaining()
                val elapsed = (SystemClock.elapsedRealtime() - calibrationStarted).toInt().coerceIn(0, CALIBRATION_MS)
                val title = getString(R.string.ride_notification_calibrating_title)
                val text = getString(
                    if (remaining > 4) R.string.ride_calibration_upright else R.string.ride_calibration_forward,
                    remaining
                )
                builder.setSmallIcon(R.drawable.ic_route)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                    .setProgress(CALIBRATION_MS, elapsed, false)
                    .addAction(
                        R.drawable.ic_close,
                        getString(R.string.ride_notification_cancel),
                        serviceActionPendingIntent(CANCEL_PREPARATION, REQUEST_CANCEL)
                    )
                signatureParts += listOf(title, text, remaining.toString())
            }

            RecordingPhase.RECORDING -> {
                val unit = ride?.odometerUnit ?: "km"
                val distance = rideDistance(ride?.distanceMeters ?: 0.0, unit)
                val speed = rideSpeed(sensorSpeed, unit)
                val title = getString(R.string.ride_recording)
                val summary = if (gpsDisabled) {
                    "$distance · ${getString(R.string.ride_notification_gps_lost)}"
                } else {
                    "$distance · $speed"
                }
                val expanded = buildString {
                    append(summary)
                    if (gpsDisabled) {
                        append('\n')
                        append(getString(R.string.ride_notification_gps_lost_detail))
                    } else if (leanEnabled && leanDegrees != null) {
                        append('\n')
                        append(getString(R.string.ride_lean))
                        append(": ")
                        append(leanDegrees)
                        append('°')
                    }
                }
                val baseTime = if (chronometerBaseWallTime > 0L) chronometerBaseWallTime
                else System.currentTimeMillis() - currentElapsedMillis()
                builder.setSmallIcon(R.drawable.ic_route)
                    .setContentTitle(title)
                    .setContentText(summary)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setWhen(baseTime)
                    .addAction(
                        R.drawable.ic_pause,
                        getString(R.string.ride_pause),
                        serviceActionPendingIntent(PAUSE, REQUEST_PAUSE)
                    )
                    .addAction(
                        R.drawable.ic_stop,
                        getString(R.string.ride_notification_finish),
                        serviceActionPendingIntent(FINISH, REQUEST_FINISH)
                    )
                if (expanded != summary) {
                    builder.setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
                }
                signatureParts += listOf(title, summary, expanded)
            }

            RecordingPhase.PAUSED -> {
                val unit = ride?.odometerUnit ?: "km"
                val distance = rideDistance(ride?.distanceMeters ?: 0.0, unit)
                val duration = rideDuration(currentElapsedMillis())
                val title = getString(R.string.ride_paused)
                val summary = if (gpsDisabled) {
                    "$distance · $duration · ${getString(R.string.ride_notification_gps_lost)}"
                } else {
                    "$distance · $duration"
                }
                val hint = if (gpsDisabled) {
                    getString(R.string.ride_notification_gps_lost_detail)
                } else {
                    getString(R.string.ride_notification_paused_hint)
                }
                val expanded = "$summary\n$hint"
                builder.setSmallIcon(R.drawable.ic_pause)
                    .setContentTitle(title)
                    .setContentText(summary)
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
                    .addAction(
                        R.drawable.ic_ride,
                        getString(R.string.ride_notification_resume),
                        serviceActionPendingIntent(RESUME, REQUEST_RESUME)
                    )
                    .addAction(
                        R.drawable.ic_stop,
                        getString(R.string.ride_notification_finish),
                        serviceActionPendingIntent(FINISH, REQUEST_FINISH)
                    )
                signatureParts += listOf(title, summary, expanded)
            }
        }

        return BuiltNotification(builder.build(), signatureParts.joinToString("|"))
    }

    private fun clearNotification() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        lastNotificationSignature = null
        notifications.cancel(NOTIFICATION_ID)
    }

    private fun stopServiceCleanly(status: RecorderStatus) {
        stopping = true
        stopInputs()
        current = null
        preparedBikeId = -1
        preparedBikeName = null
        preparationFix = null
        chronometerBaseWallTime = 0L
        gpsDisabled = false
        phase = RecordingPhase.IDLE
        mutableStatus.value = status
        clearNotification()
        if (lastStartId != -1) stopSelf(lastStartId) else stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Cancel GPS preparation if the app is swiped away before a ride begins;
        // keep active or paused rides alive so tracking continues in the background.
        if (current == null && phase in listOf(RecordingPhase.SEARCHING_GPS, RecordingPhase.GPS_READY, RecordingPhase.CALIBRATING)) {
            stopServiceCleanly(RecorderStatus())
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopping = true
        stopInputs()
        commands.close()
        scope.cancel()
        mutableStatus.value = mutableStatus.value.copy(running = false, speed = 0f, phase = RecordingPhase.IDLE)
        clearNotification()
        super.onDestroy()
    }

    companion object {
        const val PREPARE = "com.gwynn7.motolog.ride.PREPARE"
        const val BEGIN = "com.gwynn7.motolog.ride.BEGIN"
        const val BEGIN_WITHOUT_LEAN = "com.gwynn7.motolog.ride.BEGIN_WITHOUT_LEAN"
        const val CANCEL_PREPARATION = "com.gwynn7.motolog.ride.CANCEL_PREPARATION"
        const val RESUME = "com.gwynn7.motolog.ride.RESUME"
        const val PAUSE = "com.gwynn7.motolog.ride.PAUSE"
        const val FINISH = "com.gwynn7.motolog.ride.FINISH"
        const val OPEN_RECORDER = "open_recorder"
        private const val BIKE_ID = "motorcycle_id"
        private const val FROM_NOTIFICATION = "from_notification"
        private const val CHANNEL = "ride_recording"
        private const val NOTIFICATION_ID = 41
        private const val REQUEST_OPEN = 41
        private const val REQUEST_PAUSE = 42
        private const val REQUEST_RESUME = 43
        private const val REQUEST_FINISH = 44
        private const val REQUEST_CANCEL = 45
        private const val CALIBRATION_MS = 6500
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 1000L
        private val mutableStatus = MutableStateFlow(RecorderStatus())
        val status = mutableStatus.asStateFlow()
        fun hasLocationPermission(context: Context) = ContextCompat.checkSelfPermission(context,
            Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        fun command(context: Context, action: String, bikeId: Int = -1) {
            val intent = Intent(context, RideRecorderService::class.java)
                .setAction(action).putExtra(BIKE_ID, bikeId)
            if (action == PREPARE || action == RESUME) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
        fun dismissNotification(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}
