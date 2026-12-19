package com.watermarkhu.mijn3park

/** Pure reconciliation of local active sessions with the server's active actions. */
internal object ActiveSessionSync {

    /** A session started this recently may not be visible in an older server response. */
    const val NEW_SESSION_GRACE_MS = 30_000L

    data class Result(
        /** The full new session list (all products). */
        val sessions: List<ActiveParkingSession>,
        /** Sessions of the synced product that disappeared server-side. */
        val removed: List<ActiveParkingSession>,
        /** Planned sessions the server auto-started and that were newly adopted. */
        val adoptedPlanned: List<PlannedSession>,
    )

    fun reconcile(
        before: List<ActiveParkingSession>,
        productId: String,
        actions: List<ActiveAction>,
        planned: List<PlannedSession>,
        now: Long,
        pendingIds: Set<String> = emptySet(),
    ): Result {
        val productSessions = before.filter { it.productId == productId }.toMutableList()
        val retained = before.filter { it.productId != productId }.toMutableList()
        val adoptedPlanned = mutableListOf<PlannedSession>()

        for (action in actions) {
            val matchIndex = productSessions.indexOfFirst { it.actionId.isNotBlank() && it.actionId == action.id }
                .takeIf { it >= 0 }
                ?: productSessions.indexOfFirst { it.plate == action.plate }
            if (matchIndex >= 0) {
                val previous = productSessions.removeAt(matchIndex)
                retained.add(
                    previous.copy(
                        actionId = action.id.ifBlank { previous.actionId },
                        productId = productId,
                        plate = action.plate,
                        nickname = action.nickname ?: previous.nickname,
                        location = action.location?.takeIf { it.isNotBlank() } ?: previous.location,
                    ),
                )
                continue
            }

            val plannedMatch = planned.firstOrNull {
                it.plate == action.plate && it.startAt <= now && it.endAt > now
            }
            val serverStart = action.timeStart?.let { Planning.parseTimestamp(it) }?.takeIf { it > 0L }
            val serverEnd = action.timeEnd?.let { Planning.parseTimestamp(it) }?.takeIf { it > 0L }
            if (plannedMatch != null) adoptedPlanned.add(plannedMatch)
            retained.add(
                ActiveParkingSession(
                    actionId = action.id,
                    productId = productId,
                    plate = action.plate,
                    nickname = action.nickname,
                    since = serverStart ?: now,
                    endAt = plannedMatch?.endAt ?: serverEnd ?: 0L,
                    fromPlan = plannedMatch != null,
                    location = action.location,
                ),
            )
        }

        // Keep very recent sessions, and ones whose action the server still lists as
        // scheduled (about to auto-start), that the response doesn't list as active.
        val (recent, gone) = productSessions.partition {
            now - it.since < NEW_SESSION_GRACE_MS || (it.actionId.isNotBlank() && it.actionId in pendingIds)
        }
        retained.addAll(recent)
        return Result(retained, gone, adoptedPlanned)
    }
}
