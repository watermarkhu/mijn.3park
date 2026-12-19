package com.watermarkhu.mijn3park

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Foreground service that keeps every active parking session running.
 *
 * The 2Park API only allows starting parking until 23:59:59 of the current
 * day ("today" and "future days" use different mechanics on the platform).
 * Each open-ended session therefore gets its own midnight renewal alarm, and
 * each planned end gets its own auto-stop alarm. Multiple plates can be active
 * at once and are stopped independently.
 */
class ParkingService : Service() {

    companion object {
        const val ACTION_START = "com.watermarkhu.mijn3park.action.START"
        const val ACTION_STOP = "com.watermarkhu.mijn3park.action.STOP"
        const val ACTION_RENEW = "com.watermarkhu.mijn3park.action.RENEW"
        const val ACTION_AUTO_STOP = "com.watermarkhu.mijn3park.action.AUTO_STOP"
        const val ACTION_SYNC = "com.watermarkhu.mijn3park.action.SYNC"
        const val EXTRA_PRODUCT_ID = "product_id"
        const val EXTRA_PLATE = "plate"
        const val EXTRA_LOCATION = "location"
        const val EXTRA_ACTION_ID = "action_id"
        const val EXTRA_END_AT = "end_at"

        const val CHANNEL_ID = NotificationChannels.ACTIVE
        const val NOTIFICATION_ID = 1

        private const val MAX_NOTIFICATION_STOP_ACTIONS = 3
        private const val RETRY_DELAY_MS = 5 * 60_000L
        private const val PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /** Invoked on the main thread whenever parking state changes. */
        @Volatile
        var onStateChanged: (() -> Unit)? = null

        @Volatile
        var lastError: String? = null

        fun start(
            context: Context,
            productId: String,
            location: String?,
            plate: String,
            endAt: Long = 0L,
        ) {
            val intent = Intent(context, ParkingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PRODUCT_ID, productId)
                .putExtra(EXTRA_LOCATION, location.orEmpty())
                .putExtra(EXTRA_PLATE, normalizePlate(plate))
                .putExtra(EXTRA_END_AT, endAt)
            startService(context, intent)
        }

        fun stop(
            context: Context,
            productId: String,
            actionId: String,
            plate: String,
        ) {
            val intent = Intent(context, ParkingService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_PRODUCT_ID, productId)
                .putExtra(EXTRA_ACTION_ID, actionId)
                .putExtra(EXTRA_PLATE, normalizePlate(plate))
            startService(context, intent)
        }

        /** Bring the running service (and its alarms/notification) in line with prefs. */
        fun sync(context: Context) {
            val app = context.applicationContext
            if (Prefs(app).activeSessions.isEmpty()) {
                app.stopService(Intent(app, ParkingService::class.java))
                return
            }
            startService(app, Intent(app, ParkingService::class.java).setAction(ACTION_SYNC))
        }

        /** Tear the service down without calling the API (logout / credential wipe). */
        fun shutdown(context: Context) {
            val app = context.applicationContext
            Prefs(app).activeSessions.forEach { cancelSessionAlarms(app, it) }
            app.stopService(Intent(app, ParkingService::class.java))
        }

        private fun startService(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelSessionAlarms(context: Context, session: ActiveParkingSession) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            alarmManager.cancel(renewPendingIntent(context, session))
            alarmManager.cancel(endPendingIntent(context, session))
        }

        private fun sessionKey(productId: String, plate: String): String = "$productId|$plate"

        private fun requestCode(action: String, session: ActiveParkingSession): Int =
            ("$action|${session.key}").hashCode() and 0x00FFFFFF

        private fun renewPendingIntent(context: Context, session: ActiveParkingSession): PendingIntent {
            val intent = sessionIntent(context, ACTION_RENEW, session)
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(context, requestCode(ACTION_RENEW, session), intent, PENDING_FLAGS)
            } else {
                PendingIntent.getService(context, requestCode(ACTION_RENEW, session), intent, PENDING_FLAGS)
            }
        }

        private fun endPendingIntent(context: Context, session: ActiveParkingSession): PendingIntent {
            val intent = sessionIntent(context, ACTION_AUTO_STOP, session)
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(context, requestCode(ACTION_AUTO_STOP, session), intent, PENDING_FLAGS)
            } else {
                PendingIntent.getService(context, requestCode(ACTION_AUTO_STOP, session), intent, PENDING_FLAGS)
            }
        }

        private fun stopPendingIntent(context: Context, session: ActiveParkingSession): PendingIntent {
            val intent = sessionIntent(context, ACTION_STOP, session)
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(context, requestCode(ACTION_STOP, session), intent, PENDING_FLAGS)
            } else {
                PendingIntent.getService(context, requestCode(ACTION_STOP, session), intent, PENDING_FLAGS)
            }
        }

        private fun sessionIntent(context: Context, action: String, session: ActiveParkingSession): Intent =
            Intent(context, ParkingService::class.java)
                .setAction(action)
                .putExtra(EXTRA_PRODUCT_ID, session.productId)
                .putExtra(EXTRA_PLATE, session.plate)
                .putExtra(EXTRA_ACTION_ID, session.actionId)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private val api get() = TwoParkApi.instance
    private val jobs = mutableMapOf<String, Job>()
    private var scheduledSessions: List<ActiveParkingSession> = emptyList()
    private var lastRenewError: String? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop(intent)
            ACTION_RENEW -> handleRenew(intent)
            ACTION_AUTO_STOP -> handleAutoStop(intent)
            ACTION_SYNC -> {
                if (prefs.activeSessions.isEmpty()) {
                    goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
                    stopSelfCompletely()
                } else {
                    goForeground(activeNotification())
                    rescheduleAll()
                    onStateChanged?.invoke()
                }
            }
            else -> {
                // Restarted by the system: resume all persisted sessions.
                if (prefs.activeSessions.isNotEmpty()) {
                    goForeground(activeNotification())
                    rescheduleAll()
                } else {
                    goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
                    stopSelfCompletely()
                }
            }
        }
        return START_STICKY
    }

    private fun launchSession(key: String, block: suspend () -> Unit) {
        jobs.remove(key)?.cancel()
        jobs[key] = scope.launch { block() }
    }

    private fun handleStart(intent: Intent) {
        val productId = intent.getStringExtra(EXTRA_PRODUCT_ID).orEmpty().ifBlank { prefs.productId }
        val plate = normalizePlate(intent.getStringExtra(EXTRA_PLATE).orEmpty())
        val location = intent.getStringExtra(EXTRA_LOCATION)?.takeIf { it.isNotBlank() }
        val endAt = intent.getLongExtra(EXTRA_END_AT, 0L)
        if (plate.isBlank() || productId.isBlank()) {
            if (prefs.activeSessions.isEmpty()) {
                goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
                stopSelfCompletely()
            } else {
                goForeground(activeNotification())
            }
            onStateChanged?.invoke()
            return
        }
        goForeground(
            if (prefs.activeSessions.isEmpty()) {
                buildSimpleNotification(getString(R.string.notification_starting))
            } else {
                activeNotification()
            },
        )
        launchSession(sessionKey(productId, plate)) {
            try {
                ensureCredentials()
                val action = withContext(Dispatchers.IO) {
                    api.start(productId, location, plate)
                }
                val now = System.currentTimeMillis()
                val session = ActiveParkingSession(
                    actionId = action.id,
                    productId = productId,
                    plate = plate,
                    nickname = action.nickname,
                    since = now,
                    endAt = endAt.takeIf { it > now } ?: 0L,
                    fromPlan = false,
                    location = location,
                )
                prefs.addOrUpdateActiveSession(session)
                lastError = null
                lastRenewError = null
                refreshBalance(productId)
                goForeground(activeNotification())
                rescheduleAll()
                SessionScheduler.onActiveSessionChanged(this@ParkingService)
                onStateChanged?.invoke()
            } catch (_: AuthFailedException) {
                handleAuthFailure()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
                if (prefs.activeSessions.isNotEmpty()) {
                    goForeground(activeNotification())
                    rescheduleAll()
                }
                onStateChanged?.invoke()
                if (prefs.activeSessions.isEmpty()) {
                    stopSelfCompletely()
                }
            }
        }
    }

    private fun handleStop(intent: Intent) {
        val productId = intent.getStringExtra(EXTRA_PRODUCT_ID).orEmpty().ifBlank { prefs.productId }
        val plate = normalizePlate(intent.getStringExtra(EXTRA_PLATE).orEmpty())
        val actionId = intent.getStringExtra(EXTRA_ACTION_ID).orEmpty()
        goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
        launchSession(sessionKey(productId, plate)) {
            var error: String? = null
            try {
                ensureCredentials()
                withContext(Dispatchers.IO) { stopOnServer(productId, plate, actionId) }
            } catch (_: AuthFailedException) {
                handleAuthFailure()
                return@launchSession
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            // Keep the session on failure so the user can retry the stop.
            val removed = prefs.findActiveSession(productId, plate).takeIf { error == null }
            if (removed != null) {
                prefs.removeActiveSession(productId, plate)
                cancelSessionAlarms(this@ParkingService, removed)
            }
            lastError = error
            SessionScheduler.onActiveSessionChanged(this@ParkingService)
            afterSessionChanged()
        }
    }

    private fun handleRenew(intent: Intent) {
        val productId = intent.getStringExtra(EXTRA_PRODUCT_ID).orEmpty().ifBlank { prefs.productId }
        val plate = normalizePlate(intent.getStringExtra(EXTRA_PLATE).orEmpty())
        val session = prefs.findActiveSession(productId, plate)
        if (session == null) {
            if (prefs.activeSessions.isEmpty()) {
                goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
                stopSelfCompletely()
            } else {
                goForeground(activeNotification())
            }
            return
        }
        goForeground(activeNotification())
        launchSession(sessionKey(productId, plate)) {
            try {
                ensureCredentials()
                val current = prefs.findActiveSession(productId, plate) ?: return@launchSession
                val active = withContext(Dispatchers.IO) { api.findActiveAction(productId, plate) }
                val newAction = active ?: withContext(Dispatchers.IO) {
                    api.start(productId, current.location, plate)
                }
                val updated = current.copy(
                    actionId = newAction.id,
                    nickname = newAction.nickname ?: current.nickname,
                )
                prefs.addOrUpdateActiveSession(updated)
                lastRenewError = null
                lastError = null
                refreshBalance(productId)
                scheduleSession(updated)
                scheduledSessions = prefs.activeSessions
                goForeground(activeNotification())
                SessionScheduler.onActiveSessionChanged(this@ParkingService)
                onStateChanged?.invoke()
            } catch (_: AuthFailedException) {
                handleAuthFailure()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: e.toString()
                lastError = message
                lastRenewError = message
                val current = prefs.findActiveSession(productId, plate)
                if (current != null) {
                    scheduleRenewRetry(current)
                    goForeground(activeNotification())
                } else if (prefs.activeSessions.isEmpty()) {
                    stopSelfCompletely()
                    return@launchSession
                }
                onStateChanged?.invoke()
            }
        }
    }

    private fun handleAutoStop(intent: Intent) {
        val productId = intent.getStringExtra(EXTRA_PRODUCT_ID).orEmpty().ifBlank { prefs.productId }
        val plate = normalizePlate(intent.getStringExtra(EXTRA_PLATE).orEmpty())
        val session = prefs.findActiveSession(productId, plate)
        if (session == null) {
            if (prefs.activeSessions.isEmpty()) {
                goForeground(buildSimpleNotification(getString(R.string.notification_stopping)))
                stopSelfCompletely()
            } else {
                goForeground(activeNotification())
            }
            return
        }
        goForeground(activeNotification())
        launchSession(sessionKey(productId, plate)) {
            var error: String? = null
            try {
                ensureCredentials()
                withContext(Dispatchers.IO) { stopOnServer(productId, plate, session.actionId) }
            } catch (_: AuthFailedException) {
                handleAuthFailure()
                return@launchSession
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            val current = prefs.findActiveSession(productId, plate).takeIf { error == null }
            if (current != null) {
                prefs.removeActiveSession(productId, plate)
                cancelSessionAlarms(this@ParkingService, current)
                SessionScheduler.onSessionEnded(this@ParkingService, current.plate)
            }
            lastError = error
            SessionScheduler.onActiveSessionChanged(this@ParkingService)
            afterSessionChanged()
        }
    }

    /**
     * Stop by the stored action id; if that id is stale (renewed or changed
     * server-side) fall back to looking the active action up by plate.
     */
    private suspend fun stopOnServer(productId: String, plate: String, actionId: String) {
        if (actionId.isNotBlank()) {
            try {
                api.stopAction(productId, actionId)
                return
            } catch (e: AuthFailedException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall through to the by-plate lookup.
            }
        }
        if (plate.isNotBlank()) api.stop(productId, plate)
    }

    /** Refresh foreground notification, alarms and listeners after prefs changed. */
    private fun afterSessionChanged() {
        if (prefs.activeSessions.isEmpty()) {
            scheduledSessions = emptyList()
            onStateChanged?.invoke()
            stopSelfCompletely()
        } else {
            rescheduleAll()
            goForeground(activeNotification())
            onStateChanged?.invoke()
        }
    }

    private suspend fun ensureCredentials() {
        // Session first ("refresh token"), then the saved credentials: the API
        // owns that decision and throws only when both are unusable.
        api.ensureSession()
    }

    /**
     * Saved credentials were rejected: full wipe (same scope as manual
     * logout), cancel every session alarm, and leave a notification behind
     * instead of retrying with dead credentials.
     */
    private fun handleAuthFailure() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        (prefs.activeSessions + scheduledSessions).distinctBy { it.key }
            .forEach { cancelSessionAlarms(this, it) }
        scheduledSessions = emptyList()
        SessionScheduler.cancelAll(this)
        prefs.clearAll()
        api.logout()
        lastRenewError = null
        notify(buildSimpleNotification(getString(R.string.notification_logged_out)))
        onStateChanged?.invoke()
        stopSelfCompletely()
    }

    /** Best-effort balance refresh for display purposes; never fails the caller. */
    private suspend fun refreshBalance(productId: String) {
        try {
            val balance = withContext(Dispatchers.IO) { api.getBalance(productId) }
            if (productId == prefs.productId) prefs.lastBalance = balance.formatted
        } catch (_: Exception) {
            // Keep the previous known balance.
        }
    }

    private fun stopSelfCompletely() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // --- Per-session alarms ---

    private fun rescheduleAll() {
        val current = prefs.activeSessions
        val currentKeys = current.map { it.key }.toSet()
        scheduledSessions.filter { it.key !in currentKeys }
            .forEach { cancelSessionAlarms(this, it) }
        current.forEach { scheduleSession(it) }
        scheduledSessions = current
    }

    private fun scheduleSession(session: ActiveParkingSession) {
        cancelSessionAlarms(this, session)
        val now = System.currentTimeMillis()
        // A known end is a planned/manual stop time. Planned multi-day sessions
        // rely on the server's later scheduled legs; manual known ends still
        // renew at midnight while they remain before the end time.
        if (session.endAt > now) {
            scheduleExactOrFallback(session.endAt, endPendingIntent(this, session))
        }
        val needsMidnightRenewal = (session.endAt == 0L) || !session.fromPlan
        if (needsMidnightRenewal) {
            scheduleExactOrFallback(nextMidnightMillis(), renewPendingIntent(this, session))
        }
    }

    private fun scheduleRenewRetry(session: ActiveParkingSession) {
        scheduleExactOrFallback(
            System.currentTimeMillis() + RETRY_DELAY_MS,
            renewPendingIntent(this, session),
        )
    }

    private fun nextMidnightMillis(): Long =
        Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 30)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun scheduleExactOrFallback(triggerAtMillis: Long, intent: PendingIntent) {
        SessionScheduler.scheduleExactOrFallback(this, triggerAtMillis, intent)
    }

    // --- Notifications ---

    private fun createChannel() {
        NotificationChannels.ensure(this)
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PENDING_FLAGS,
    )

    private fun activeNotification(): Notification {
        val sessions = prefs.activeSessions
        if (sessions.isEmpty()) {
            return buildSimpleNotification(getString(R.string.notification_stopping))
        }
        val title: String
        val text: String
        val lines = mutableListOf<String>()
        if (sessions.size == 1) {
            val session = sessions[0]
            title = getString(
                if (session.fromPlan) R.string.notification_title_planned else R.string.notification_title
            )
            val since = formatClock(session.since)
            val balance = if (session.productId == prefs.productId) prefs.lastBalance else ""
            text = when {
                balance.isNotBlank() && session.endAt > 0L -> getString(
                    R.string.notification_text_balance_until,
                    session.plate, since, balance, formatNotifEnd(session.endAt),
                )
                balance.isNotBlank() -> getString(
                    R.string.notification_text_balance, session.plate, since, balance,
                )
                session.endAt > 0L -> getString(
                    R.string.notification_text_until, session.plate, since, formatNotifEnd(session.endAt),
                )
                else -> getString(R.string.notification_text, session.plate, since)
            }
            lines.add(text)
        } else {
            title = resources.getQuantityString(R.plurals.notification_title_multi, sessions.size, sessions.size)
            text = sessions.joinToString(", ") { it.plate }
            sessions.forEach { session ->
                val since = formatClock(session.since)
                lines.add(
                    if (session.endAt > 0L) {
                        getString(
                            R.string.notification_text_until,
                            session.plate, since, formatNotifEnd(session.endAt),
                        )
                    } else {
                        getString(R.string.notification_text, session.plate, since)
                    },
                )
            }
        }
        lastRenewError?.let { error ->
            lines.add(getString(R.string.notification_renew_failed, error))
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_car)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(contentIntent())
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(
                sessions.minOfOrNull { it.since.takeIf { time -> time > 0L } ?: System.currentTimeMillis() }
                    ?: System.currentTimeMillis()
            )

        if (sessions.size <= MAX_NOTIFICATION_STOP_ACTIONS) {
            sessions.forEach { session ->
                val label = if (sessions.size == 1) {
                    getString(R.string.notification_action_stop)
                } else {
                    getString(R.string.notification_action_stop_plate, session.plate)
                }
                builder.addAction(
                    android.R.drawable.ic_media_pause,
                    label,
                    stopPendingIntent(this, session),
                )
            }
        }
        return builder.build()
    }

    private fun buildSimpleNotification(
        text: String,
        titleRes: Int = R.string.notification_title,
    ): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_car)
        .setContentTitle(getString(titleRes))
        .setContentText(text)
        .setContentIntent(contentIntent())
        .setCategory(Notification.CATEGORY_STATUS)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(true)
        .setWhen(System.currentTimeMillis())
        .build()

    private fun formatClock(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(if (millis > 0L) millis else System.currentTimeMillis()))

    /** Short end-time form: "18:00" today, "5 Mar 10:00" on another day. */
    private fun formatNotifEnd(endAtMillis: Long): String {
        val endDay = Calendar.getInstance().apply { timeInMillis = endAtMillis }
        val today = Calendar.getInstance()
        val sameDay = endDay[Calendar.YEAR] == today[Calendar.YEAR] &&
            endDay[Calendar.DAY_OF_YEAR] == today[Calendar.DAY_OF_YEAR]
        val pattern = if (sameDay) "HH:mm" else "d MMM HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(endAtMillis))
    }

    private fun notify(notification: Notification) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    /**
     * Promote this service to the foreground with the manifest-declared
     * [ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE] type. Android 14+
     * requires the type both in the manifest and when starting the service.
     */
    @SuppressLint("InlinedApi")
    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        scope.cancel()
        super.onDestroy()
    }
}
