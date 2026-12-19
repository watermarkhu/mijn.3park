package com.watermarkhu.mijn3park

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

/**
 * A future parking session with absolute timestamps, merged from the server's
 * same-day legs. Persisted locally so notifications can be scheduled without
 * re-contacting the API; refreshed whenever the app opens.
 */
data class PlannedSession(val plate: String, val startAt: Long, val endAt: Long)

/**
 * One parking action currently active (or adopted from the server) for a
 * product. Sessions are identified by [productId] + [plate] locally; [actionId]
 * is the server action stopped by `stop_action.json`.
 */
data class ActiveParkingSession(
    val actionId: String,
    val productId: String,
    val plate: String,
    val nickname: String? = null,
    val since: Long = 0L,
    val endAt: Long = 0L,
    val fromPlan: Boolean = false,
    val location: String? = null,
) {
    val key: String
        get() = "$productId|$plate"
}

/**
 * App state persisted in AES256-GCM [EncryptedSharedPreferences], backed by a
 * key in the Android Keystore. Protects the stored account credentials at rest.
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences = createPrefs(context.applicationContext)

    private fun createPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return try {
            buildEncrypted(context, masterKey)
        } catch (_: Exception) {
            // Keystore key or backing file became unreadable (e.g. corruption):
            // discard and recreate so the app stays usable. Requires re-login.
            deletePrefs(context)
            buildEncrypted(context, masterKey)
        }
    }

    private fun deletePrefs(context: Context) {
        context.deleteSharedPreferences(PREFS_NAME)
    }

    private fun buildEncrypted(context: Context, masterKey: MasterKey): SharedPreferences =
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    private companion object {
        const val PREFS_NAME = "mijn3park_secure"
        const val KEY_PLANNED_BY_PRODUCT = "planned_sessions_by_product"
        const val KEY_PLANNED_LEGACY = "planned_sessions"
        const val KEY_ACTIVE_SESSIONS = "active_sessions"
        const val KEY_ACTIVE_PLATE_LEGACY = "active_plate"
        const val KEY_ACTIVE_SINCE_LEGACY = "active_since"
        const val KEY_ACTIVE_END_LEGACY = "active_end_at"
        const val KEY_ACTIVE_FROM_PLAN_LEGACY = "active_from_plan"
    }

    var email: String
        get() = prefs.getString("email", "") ?: ""
        set(value) = prefs.edit().putString("email", value).apply()

    var password: String
        get() = prefs.getString("password", "") ?: ""
        set(value) = prefs.edit().putString("password", value).apply()

    val hasCredentials: Boolean
        get() = email.isNotBlank() && password.isNotBlank()

    var productId: String
        get() = prefs.getString("product_id", "") ?: ""
        set(value) = prefs.edit().putString("product_id", value).apply()

    var productName: String
        get() = prefs.getString("product_name", "") ?: ""
        set(value) = prefs.edit().putString("product_name", value).apply()

    var productLocation: String
        get() = prefs.getString("product_location", "") ?: ""
        set(value) = prefs.edit().putString("product_location", value).apply()

    var productCategoryId: String
        get() = prefs.getString("product_category_id", "") ?: ""
        set(value) = prefs.edit().putString("product_category_id", value).apply()

    /** Product preselected at app start; empty means "last used". */
    var defaultProductId: String
        get() = prefs.getString("default_product_id", "") ?: ""
        set(value) = prefs.edit().putString("default_product_id", value).apply()

    /** True once the first-run product picker has been shown. */
    var productPickerShown: Boolean
        get() = prefs.getBoolean("product_picker_shown", false)
        set(value) = prefs.edit().putBoolean("product_picker_shown", value).apply()

    /** Locally saved plates, most recently used first. */
    var savedPlates: List<String>
        get() {
            val raw = prefs.getString("saved_plates", "[]") ?: "[]"
            return try {
                val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optString(it).takeIf { p -> p.isNotBlank() } }
        } catch (_: Exception) {
            emptyList()
        }
        }
        set(value) {
            val array = JSONArray()
            value.forEach { array.put(it) }
            prefs.edit().putString("saved_plates", array.toString()).apply()
        }

    fun rememberPlate(plate: String) {
        val normalized = normalizePlate(plate)
        savedPlates = (listOf(normalized) + savedPlates.filter { it != normalized }).take(10)
    }

    /** Last known account balance, formatted for display (e.g. "€ 12,34"). */
    var lastBalance: String
        get() = prefs.getString("last_balance", "") ?: ""
        set(value) = prefs.edit().putString("last_balance", value).apply()

    // Active parking sessions, kept in sync by the API sync and ParkingService.

    /**
     * All currently active parking sessions. Persisted as a JSON array; the
     * legacy single-session keys are migrated once and removed.
     */
    var activeSessions: List<ActiveParkingSession>
        get() {
            val raw = prefs.getString(KEY_ACTIVE_SESSIONS, null)
            if (raw != null) {
                return try {
                    parseActiveSessions(JSONArray(raw))
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return migrateLegacyActiveSession()
        }
        set(value) {
            val array = JSONArray()
            value.forEach { session ->
                array.put(
                    JSONObject().apply {
                        put("action_id", session.actionId)
                        put("product_id", session.productId)
                        put("plate", session.plate)
                        put("nickname", session.nickname.orEmpty())
                        put("since", session.since)
                        put("end_at", session.endAt)
                        put("from_plan", session.fromPlan)
                        put("location", session.location.orEmpty())
                    },
                )
            }
            prefs.edit {
                putString(KEY_ACTIVE_SESSIONS, array.toString())
                remove(KEY_ACTIVE_PLATE_LEGACY)
                remove(KEY_ACTIVE_SINCE_LEGACY)
                remove(KEY_ACTIVE_END_LEGACY)
                remove(KEY_ACTIVE_FROM_PLAN_LEGACY)
            }
        }

    private fun parseActiveSessions(array: JSONArray): List<ActiveParkingSession> =
        buildList {
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: continue
                val plate = normalizePlate(obj.optString("plate"))
                if (plate.isBlank()) continue
                val productId = obj.optString("product_id")
                if (productId.isBlank()) continue
                add(
                    ActiveParkingSession(
                        actionId = obj.optString("action_id"),
                        productId = productId,
                        plate = plate,
                        nickname = obj.optString("nickname").takeIf { it.isNotBlank() },
                        since = obj.optLong("since", 0L),
                        endAt = obj.optLong("end_at", 0L),
                        fromPlan = obj.optBoolean("from_plan", false),
                        location = obj.optString("location").takeIf { it.isNotBlank() },
                    ),
                )
            }
        }

    private fun migrateLegacyActiveSession(): List<ActiveParkingSession> {
        val plate = normalizePlate(prefs.getString(KEY_ACTIVE_PLATE_LEGACY, "").orEmpty())
        if (plate.isBlank()) return emptyList()
        val session = ActiveParkingSession(
            actionId = "",
            productId = productId,
            plate = plate,
            since = prefs.getLong(KEY_ACTIVE_SINCE_LEGACY, 0L),
            endAt = prefs.getLong(KEY_ACTIVE_END_LEGACY, 0L),
            fromPlan = prefs.getBoolean(KEY_ACTIVE_FROM_PLAN_LEGACY, false),
        )
        activeSessions = listOf(session)
        return listOf(session)
    }

    val isParking: Boolean
        get() = activeSessions.isNotEmpty()

    fun findActiveSession(productId: String, plate: String): ActiveParkingSession? {
        val normalized = normalizePlate(plate)
        return activeSessions.firstOrNull { it.productId == productId && it.plate == normalized }
    }

    /** Add a session, replacing any existing session for the same product/plate. */
    fun addOrUpdateActiveSession(session: ActiveParkingSession) {
        val updated = activeSessions.toMutableList()
        val index = updated.indexOfFirst {
            it.productId == session.productId && it.plate == session.plate
        }
        if (index >= 0) updated[index] = session else updated.add(session)
        activeSessions = updated
    }

    fun removeActiveSession(productId: String, plate: String) {
        val normalized = normalizePlate(plate)
        activeSessions = activeSessions.filterNot {
            it.productId == productId && it.plate == normalized
        }
    }

    /**
     * Internal planned-session state, keyed by product id. Refreshed from the
     * server whenever the app opens (and when the Planned tab is shown), so
     * externally added or removed sessions converge. Also keeps sessions that
     * already started but have not ended yet, so their end (and reminder) alarms
     * survive a server-side auto-start.
     */
    var plannedSessionsByProduct: Map<String, List<PlannedSession>>
        get() {
            val raw = prefs.getString(KEY_PLANNED_BY_PRODUCT, null)
                ?: return migrateLegacyPlannedSessions()
            return try {
                val obj = JSONObject(raw)
                buildMap {
                    for (productId in obj.keys()) {
                        put(productId, parsePlannedSessions(obj.optJSONArray(productId)))
                    }
                }
            } catch (_: Exception) {
                emptyMap()
            }
        }
        set(value) {
            val obj = JSONObject()
            value.forEach { (productId, sessions) ->
                obj.put(productId, plannedSessionsJson(sessions))
            }
            prefs.edit { putString(KEY_PLANNED_BY_PRODUCT, obj.toString()) }
        }

    /** Planned sessions recorded for [productId] (empty when none). */
    fun plannedSessions(productId: String): List<PlannedSession> =
        plannedSessionsByProduct[productId].orEmpty()

    /** Replace the stored planned sessions for [productId]. */
    fun setPlannedSessions(productId: String, sessions: List<PlannedSession>) {
        val updated = plannedSessionsByProduct.toMutableMap()
        if (sessions.isEmpty()) updated.remove(productId) else updated[productId] = sessions
        plannedSessionsByProduct = updated
    }

    /** Every recorded planned session, across all products. */
    fun allPlannedSessions(): List<PlannedSession> =
        plannedSessionsByProduct.values.flatten()

    fun clearPlannedSessions() {
        prefs.edit {
            remove(KEY_PLANNED_BY_PRODUCT)
            remove(KEY_PLANNED_LEGACY)
        }
    }

    /** One-time upgrade of the pre-per-product single list. */
    private fun migrateLegacyPlannedSessions(): Map<String, List<PlannedSession>> {
        val raw = prefs.getString(KEY_PLANNED_LEGACY, null) ?: return emptyMap()
        val pid = productId
        if (pid.isBlank()) return emptyMap()
        val sessions = try {
            parsePlannedSessions(JSONArray(raw))
        } catch (_: Exception) {
            emptyList()
        }
        if (sessions.isEmpty()) return emptyMap()
        val migrated = mapOf(pid to sessions)
        plannedSessionsByProduct = migrated
        prefs.edit { remove(KEY_PLANNED_LEGACY) }
        return migrated
    }

    private fun parsePlannedSessions(array: JSONArray?): List<PlannedSession> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val plate = obj.optString("plate")
            if (plate.isBlank()) return@mapNotNull null
            PlannedSession(plate, obj.optLong("start"), obj.optLong("end"))
        }
    }

    private fun plannedSessionsJson(sessions: List<PlannedSession>): JSONArray {
        val array = JSONArray()
        sessions.forEach { session ->
            array.put(
                JSONObject().apply {
                    put("plate", session.plate)
                    put("start", session.startAt)
                    put("end", session.endAt)
                },
            )
        }
        return array
    }

    /** Reminder cadence in minutes while a session is active; 0 means off. */
    var reminderIntervalMinutes: Int
        get() = prefs.getInt("reminder_interval_minutes", 0)
        set(value) = prefs.edit { putInt("reminder_interval_minutes", value) }

    /** Dedupe key ("plate|startAt") of the last posted session-started event. */
    var lastSessionEventKey: String
        get() = prefs.getString("last_session_event_key", "") ?: ""
        set(value) = prefs.edit { putString("last_session_event_key", value) }

    fun clearActiveParking() {
        activeSessions = emptyList()
    }

    fun clearAll() {
        prefs.edit { clear() }
    }

    /**
     * The 2Park session cookie from the last sign-in — the app's "refresh
     * token". Persisted (encrypted, like the credentials) so a cold start can
     * reuse the session before falling back to a full sign-in. Empty when there
     * is none; cleared on logout.
     *
     * Declared after everything else so the properties above keep their line
     * numbers, which `app/lint-baseline.xml` refers to.
     */
    var sessionCookie: String
        get() = prefs.getString("session_cookie", "") ?: ""
        set(value) = prefs.edit { putString("session_cookie", value) }
}
