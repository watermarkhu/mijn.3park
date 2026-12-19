package com.watermarkhu.mijn3park

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveSessionLogicTest {

    private fun action(
        id: String,
        state: String = "ACTIVE",
        chained: Boolean = false,
        child: String = "",
        start: String = "01-01-2026 10:00:00",
        end: String = "01-01-2026 23:59:59",
    ): JSONObject = JSONObject()
        .put("atn_id", id)
        .put("atn_state", state)
        .put("atn_chained", if (chained) "YES" else "NO")
        .put("atn_chained_child_id", child)
        .put(
            "atn_parameters",
            JSONArray()
                .put(JSONObject().put("prr_label", "MBR_IDENT").put("prr_value", "AB12CD"))
                .put(JSONObject().put("prr_label", "TIMESTART").put("prr_value", start))
                .put(JSONObject().put("prr_label", "TIMEEND").put("prr_value", end))
                .put(JSONObject().put("prr_label", "LOCATION").put("prr_value", "LOC1")),
        )

    private fun parse(vararg a: JSONObject): List<ActiveAction> =
        ActiveActionParser.parse(JSONArray(a.toList()), "AB12CD", null)

    @Test
    fun ignoresNonActiveActions() {
        assertTrue(parse(action("1", state = "SCHEDULED"), action("2", state = "ENDED")).isEmpty())
    }

    @Test
    fun chainCollapsesToOneSessionWithTerminalId() {
        val result = parse(
            action("1", chained = true, child = "2", start = "01-01-2026 10:00:00", end = "01-01-2026 23:59:59"),
            action("2", start = "02-01-2026 00:00:00", end = "02-01-2026 23:59:59"),
        )
        assertEquals(1, result.size)
        assertEquals("2", result[0].id)
        assertEquals("01-01-2026 10:00:00", result[0].timeStart)
        assertEquals("02-01-2026 23:59:59", result[0].timeEnd)
        assertEquals("LOC1", result[0].location)
    }

    @Test
    fun unchainedActionsAreSeparateSessions() {
        assertEquals(2, parse(action("1"), action("2")).size)
    }

    // --- reconcile ---

    private fun serverAction(id: String, plate: String) = ActiveAction(
        id = id, plate = plate, nickname = null,
        timeStart = "01-01-2026 10:00:00", timeEnd = "01-01-2026 23:59:59", location = null,
    )

    private fun session(plate: String, product: String = "P1", actionId: String = "", since: Long = 0L) =
        ActiveParkingSession(actionId = actionId, productId = product, plate = plate, since = since)

    @Test
    fun adoptsExternallyStartedAction() {
        val r = ActiveSessionSync.reconcile(emptyList(), "P1", listOf(serverAction("9", "AA1")), emptyList(), 1_000_000L)
        assertEquals(listOf("AA1"), r.sessions.map { it.plate })
        assertEquals("9", r.sessions[0].actionId)
        assertTrue(r.removed.isEmpty())
    }

    @Test
    fun updatesMatchingSessionAndKeepsOtherProducts() {
        val before = listOf(session("AA1", actionId = "1"), session("ZZ9", product = "P2", actionId = "5"))
        val r = ActiveSessionSync.reconcile(before, "P1", listOf(serverAction("2", "AA1")), emptyList(), 1_000_000L)
        assertEquals(setOf("AA1", "ZZ9"), r.sessions.map { it.plate }.toSet())
        assertEquals("2", r.sessions.first { it.plate == "AA1" }.actionId)
        assertTrue(r.removed.isEmpty())
    }

    @Test
    fun dropsSessionMissingOnServer() {
        val now = 10_000_000L
        val old = session("AA1", actionId = "1", since = now - ActiveSessionSync.NEW_SESSION_GRACE_MS - 1)
        val r = ActiveSessionSync.reconcile(listOf(old), "P1", emptyList(), emptyList(), now)
        assertTrue(r.sessions.isEmpty())
        assertEquals(listOf(old), r.removed)
    }

    @Test
    fun keepsVeryRecentSessionMissingOnServer() {
        val now = 10_000_000L
        val fresh = session("AA1", actionId = "1", since = now - 1_000)
        val r = ActiveSessionSync.reconcile(listOf(fresh), "P1", emptyList(), emptyList(), now)
        assertEquals(listOf(fresh), r.sessions)
        assertTrue(r.removed.isEmpty())
    }

    @Test
    fun keepsSessionWhoseActionIsStillScheduled() {
        val now = 10_000_000L
        val old = session("AA1", actionId = "7", since = now - ActiveSessionSync.NEW_SESSION_GRACE_MS - 1)
        val r = ActiveSessionSync.reconcile(listOf(old), "P1", emptyList(), emptyList(), now, pendingIds = setOf("7"))
        assertEquals(listOf(old), r.sessions)
        assertTrue(r.removed.isEmpty())
    }

    @Test
    fun otherProductSessionsAreNeverRemoved() {
        val other = session("ZZ9", product = "P2", since = 0L)
        val r = ActiveSessionSync.reconcile(listOf(other), "P1", emptyList(), emptyList(), 99_000_000L)
        assertEquals(listOf(other), r.sessions)
    }
}
