package com.watermarkhu.mijn3park

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Pure reminder-chain arithmetic, kept free of Android types so it can be
 * unit-tested. All times are epoch milliseconds.
 */
object ReminderMath {

    /** Off, 30 min, 1, 2, 4, 8, 16 and 24 hours. */
    val INTERVAL_OPTIONS = listOf(0, 30, 60, 120, 240, 480, 960, 1440)

    /**
     * Time of the next "still parking" reminder, or `null` when there should be
     * none: reminders are off, or the next tick would land on/after the session
     * end. [endAt] `0` means the session is open-ended.
     */
    fun nextReminderAt(now: Long, intervalMinutes: Int, endAt: Long): Long? {
        if (intervalMinutes <= 0) return null
        val next = now + intervalMinutes * 60_000L
        if (endAt > 0L && next >= endAt) return null
        return next
    }
}

/**
 * Pure recomputation of the persisted planned-session store, kept free of Android
 * types so it can be unit-tested.
 *
 * The store is rebuilt from authoritative server state: the scheduled sessions
 * ([merged]) plus any previously stored session that is currently running and
 * still backed by an active server action. A running session is clamped to that
 * action's end so a canceled future leg is not revived, and contiguous legs are
 * merged so a multi-day plan stays a single session.
 */
object SessionPrune {

    /** Same join tolerance [Planning] uses between same-day legs. */
    private const val JOIN_TOLERANCE_MS = Planning.JOIN_TOLERANCE_MS

    fun valid(
        previous: List<PlannedSession>,
        merged: List<PlannedSession>,
        activeEnds: Map<String, Long>,
        now: Long,
    ): List<PlannedSession> {
        val running = previous.mapNotNull { prev ->
            if (prev.startAt > now || prev.endAt <= now) return@mapNotNull null
            // Only keep an in-progress session while the server still reports an
            // active action for its plate; clamp the end to that action so a
            // canceled future leg does not linger.
            val activeEnd = activeEnds[prev.plate]?.takeIf { it > 0L } ?: return@mapNotNull null
            prev.copy(endAt = minOf(prev.endAt, activeEnd))
        }
        return merge(merged + running).filter { it.endAt > now }
    }

    /** Collapse contiguous same-plate sessions (a running leg plus later legs). */
    private fun merge(sessions: List<PlannedSession>): List<PlannedSession> {
        val out = mutableListOf<PlannedSession>()
        for (session in sessions.sortedBy { it.startAt }) {
            val last = out.lastOrNull()
            if (last != null && last.plate == session.plate &&
                session.startAt <= last.endAt + JOIN_TOLERANCE_MS
            ) {
                out[out.lastIndex] = last.copy(endAt = maxOf(last.endAt, session.endAt))
            } else {
                out.add(session)
            }
        }
        return out
    }
}

/**
 * Owns every notification alarm the app schedules: "session started" /
 * "session ended" for planned sessions, and the recurring "still parking"
 * reminder chain. State is derived from [Prefs] so it survives process death
 * and (with [BootReceiver]) a reboot.
 */
object SessionScheduler {

    private const val EVENTS_NOTIFICATION_ID = 10
    private const val REMINDER_NOTIFICATION_ID = 11

    /** One fixed slot for the single reminder chain. */
    private const val REMINDER_REQUEST_CODE = Int.MAX_VALUE

    // --- Public API ---

    /**
     * Persist the freshly merged planned sessions for [productId] and reschedule
     * its alarms. Sessions that already started but have not ended are carried
     * over (while their plate is active on the server) so the server-side
     * auto-start does not drop their end (and reminder) alarms.
     */
    fun onPlannedSessionsUpdated(
        context: Context,
        productId: String,
        merged: List<PlannedSession>,
        activeEnds: Map<String, Long>,
    ) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        val previous = prefs.plannedSessions(productId)
        cancelPlannedAlarms(app, previous)
        val sessions = SessionPrune.valid(previous, merged, activeEnds, now)
        prefs.setPlannedSessions(productId, sessions)
        schedulePlannedAlarms(app, sessions, now)
        scheduleReminders(app, prefs)
    }

    /** Re-register every alarm from persisted state (e.g. after a reboot). */
    fun rescheduleAll(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        for ((productId, sessions) in prefs.plannedSessionsByProduct) {
            val kept = sessions.filter { it.endAt > now }
            prefs.setPlannedSessions(productId, kept)
            schedulePlannedAlarms(app, kept, now)
        }
        scheduleReminders(app, prefs)
    }

    fun setReminderInterval(context: Context, minutes: Int) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        prefs.reminderIntervalMinutes = minutes
        scheduleReminders(app, prefs)
    }

    /** Cancel every scheduled alarm and forget the persisted sessions. */
    fun cancelAll(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        prefs.plannedSessionsByProduct.values.forEach { cancelPlannedAlarms(app, it) }
        cancelReminderAlarm(app)
        prefs.clearPlannedSessions()
    }

    /** Re-evaluate reminders after a session starts or stops. */
    fun onActiveSessionChanged(context: Context) {
        val app = context.applicationContext
        scheduleReminders(app, Prefs(app))
    }

    // --- Alarm entry points (called by SessionAlarmReceiver / ParkingService) ---

    fun onSessionStarted(context: Context, plate: String, startAt: Long) {
        val app = context.applicationContext
        notifySessionStarted(app, plate, startAt)
        scheduleReminders(app, Prefs(app))
    }

    fun onSessionEnded(context: Context, plate: String) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        postSessionEvent(
            app,
            title = app.getString(R.string.notification_parking_ended),
            text = app.getString(R.string.notification_session_ended, plate),
        )
        scheduleReminders(app, prefs)
    }

    fun onReminder(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        cancelReminderAlarm(app)
        val sessions = currentSessions(prefs, now)
        if (sessions.isEmpty()) return
        // One shared alarm drives the chain: remind for every running session.
        sessions.forEach { postSessionReminder(app, it.plate) }
        scheduleReminders(app, prefs)
    }

    /**
     * Post a "session started" event once per session. Both the start alarm and
     * the app's server sync can observe the same start; the persisted key
     * dedupes them.
     */
    fun notifySessionStarted(context: Context, plate: String, startAt: Long) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val key = "$plate|$startAt"
        if (prefs.lastSessionEventKey == key) return
        prefs.lastSessionEventKey = key
        postSessionEvent(
            app,
            title = app.getString(R.string.notification_title),
            text = app.getString(R.string.notification_session_started, plate),
        )
    }

    /**
     * Drop the one-shot "session started" notification. Called once the ongoing
     * foreground notification takes over, so the session is not announced twice.
     */
    fun clearStartedEvent(context: Context) {
        val manager = context.applicationContext
            .getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(EVENTS_NOTIFICATION_ID)
    }

    // --- Scheduling ---

    fun scheduleExactOrFallback(context: Context, triggerAtMillis: Long, intent: PendingIntent) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val exact = (Build.VERSION.SDK_INT < 31) || alarmManager.canScheduleExactAlarms()
        if (exact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, intent)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, intent)
        }
    }

    private fun schedulePlannedAlarms(context: Context, sessions: List<PlannedSession>, now: Long) {
        for (session in sessions) {
            if (session.startAt > now) {
                scheduleExactOrFallback(
                    context,
                    session.startAt,
                    sessionPendingIntent(context, session, SessionAlarmReceiver.ACTION_SESSION_STARTED),
                )
            }
            if (session.endAt > now) {
                scheduleExactOrFallback(
                    context,
                    session.endAt,
                    sessionPendingIntent(context, session, SessionAlarmReceiver.ACTION_SESSION_ENDED),
                )
            }
        }
    }

    private fun cancelPlannedAlarms(context: Context, sessions: List<PlannedSession>) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        for (session in sessions) {
            alarmManager.cancel(
                sessionPendingIntent(context, session, SessionAlarmReceiver.ACTION_SESSION_STARTED),
            )
            alarmManager.cancel(
                sessionPendingIntent(context, session, SessionAlarmReceiver.ACTION_SESSION_ENDED),
            )
        }
    }

    private fun scheduleReminders(context: Context, prefs: Prefs) {
        cancelReminderAlarm(context)
        val now = System.currentTimeMillis()
        val interval = prefs.reminderIntervalMinutes
        val next = currentSessions(prefs, now).mapNotNull { session ->
            ReminderMath.nextReminderAt(now, interval, session.endAt)
                ?.let { at -> session to at }
        }.minByOrNull { it.second } ?: return
        scheduleExactOrFallback(context, next.second, reminderPendingIntent(context, next.first))
    }

    private fun cancelReminderAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(reminderPendingIntent(context, PlannedSession("", 0L, 0L)))
    }

    /**
     * Sessions the reminder chain belongs to: every running manual session
     * (clamped to its planned end when known), plus planned sessions whose
     * window currently contains [now] and that are not already represented by
     * an active session.
     */
    private fun currentSessions(prefs: Prefs, now: Long): List<PlannedSession> {
        val active = prefs.activeSessions.map { session ->
            val end = when {
                session.endAt > 0L -> session.endAt
                else -> prefs.allPlannedSessions()
                    .filter { it.plate == session.plate && it.endAt > now }
                    .maxOfOrNull { it.endAt } ?: 0L
            }
            PlannedSession(session.plate, session.since, end)
        }
        val activePlates = active.map { it.plate }.toSet()
        val planned = prefs.allPlannedSessions().filter {
            it.startAt <= now && now < it.endAt && it.plate !in activePlates
        }
        return active + planned
    }

    private fun sessionPendingIntent(
        context: Context,
        session: PlannedSession,
        action: String,
    ): PendingIntent {
        val intent = Intent(context, SessionAlarmReceiver::class.java)
            .setAction(action)
            .putExtra(SessionAlarmReceiver.EXTRA_PLATE, session.plate)
            .putExtra(SessionAlarmReceiver.EXTRA_START, session.startAt)
            .putExtra(SessionAlarmReceiver.EXTRA_END, session.endAt)
        return PendingIntent.getBroadcast(
            context,
            sessionRequestCode(session, action),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun reminderPendingIntent(context: Context, session: PlannedSession): PendingIntent {
        val intent = Intent(context, SessionAlarmReceiver::class.java)
            .setAction(SessionAlarmReceiver.ACTION_REMINDER)
            .putExtra(SessionAlarmReceiver.EXTRA_PLATE, session.plate)
            .putExtra(SessionAlarmReceiver.EXTRA_END, session.endAt)
        return PendingIntent.getBroadcast(
            context,
            REMINDER_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Stable per session and action, so recomputing cancels the same alarm. */
    private fun sessionRequestCode(session: PlannedSession, action: String): Int =
        ("$action|${session.plate}|${session.startAt}").hashCode() and 0x00FFFFFF

    // --- Notifications ---

    private fun postSessionEvent(context: Context, title: String, text: String) {
        post(context, NotificationChannels.EVENTS, EVENTS_NOTIFICATION_ID, title, text)
    }

    private fun postSessionReminder(context: Context, plate: String) {
        post(
            context,
            NotificationChannels.REMINDERS,
            REMINDER_NOTIFICATION_ID + 1000 + (plate.hashCode() and 0xFFFF),
            context.getString(R.string.notification_title),
            context.getString(R.string.notification_session_reminder, plate),
        )
    }

    private fun post(context: Context, channel: String, id: Int, title: String, text: String) {
        if (!notificationsAllowed(context)) return
        NotificationChannels.ensure(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_car)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .build()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.notify(id, notification)
    }

    /** API 33+ runtime permission; always allowed below that. */
    private fun notificationsAllowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
