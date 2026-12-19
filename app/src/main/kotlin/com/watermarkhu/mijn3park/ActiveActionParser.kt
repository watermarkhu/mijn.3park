package com.watermarkhu.mijn3park

import org.json.JSONArray
import org.json.JSONObject

/** Pure parsing of 2Park `mbr_actions` into [ActiveAction]s (unit-testable). */
internal object ActiveActionParser {

    fun paramByLabel(params: JSONArray?, label: String): String? {
        if (params == null) return null
        for (i in 0 until params.length()) {
            val param = params.optJSONObject(i) ?: continue
            if (param.optString("prr_label") == label) {
                return param.optString("prr_value").takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    fun paramAt(params: JSONArray?, index: Int): String? {
        if (params == null || index < 0 || index >= params.length()) return null
        return params.optJSONObject(index)?.optString("prr_value")?.takeIf { it.isNotBlank() }
    }

    private fun activeActionFrom(
        action: JSONObject,
        plate: String,
        nickname: String?,
        startAction: JSONObject = action,
        endAction: JSONObject = action,
    ): ActiveAction? {
        val id = action.optString("atn_id").takeIf { it.isNotBlank() } ?: return null
        val params = action.optJSONArray("atn_parameters")
        val startParams = startAction.optJSONArray("atn_parameters")
        val endParams = endAction.optJSONArray("atn_parameters")
        return ActiveAction(
            id = id,
            plate = plate,
            nickname = nickname,
            timeStart = paramByLabel(startParams, "TIMESTART") ?: paramAt(startParams, 1),
            timeEnd = paramByLabel(endParams, "TIMEEND") ?: paramAt(endParams, 2),
            location = paramByLabel(endParams, "LOCATION") ?: paramAt(endParams, 3)
                ?: paramByLabel(params, "LOCATION") ?: paramAt(params, 3),
        )
    }

    /**
     * Collect every active action for one member. A chain of ACTIVE actions
     * (atn_chained=YES linking via atn_chained_child_id) is one session; the
     * current/terminal action id is the one the stop endpoint expects.
     */
    fun parse(
        actions: JSONArray?,
        plate: String,
        nickname: String?,
    ): List<ActiveAction> {
        if (actions == null) return emptyList()
        val active = LinkedHashMap<String, JSONObject>()
        for (i in 0 until actions.length()) {
            val action = actions.optJSONObject(i) ?: continue
            if (action.optString("atn_state") != "ACTIVE") continue
            val id = action.optString("atn_id")
            if (id.isBlank()) continue
            active[id] = action
        }
        if (active.isEmpty()) return emptyList()

        val childIds = mutableSetOf<String>()
        for (action in active.values) {
            if (action.optString("atn_chained") != "YES") continue
            val child = action.optString("atn_chained_child_id")
            if (child.isNotBlank() && child != action.optString("atn_id") && active.containsKey(child)) {
                childIds.add(child)
            }
        }

        val result = mutableListOf<ActiveAction>()
        val visited = mutableSetOf<String>()
        fun addChain(headId: String) {
            if (!visited.add(headId)) return
            var current = active[headId] ?: return
            var terminal = current
            while (true) {
                if (current.optString("atn_chained") != "YES") break
                val childId = current.optString("atn_chained_child_id")
                if (childId.isBlank() || !active.containsKey(childId) || !visited.add(childId)) break
                current = active.getValue(childId)
                terminal = current
            }
            activeActionFrom(terminal, plate, nickname, startAction = active.getValue(headId), endAction = terminal)
                ?.let { result.add(it) }
        }

        // Process chain heads first, then any leftover active actions.
        for (id in active.keys) {
            if (id !in childIds) addChain(id)
        }
        for (id in active.keys) {
            if (id !in visited) addChain(id)
        }
        return result.sortedWith(
            compareBy(
                { Planning.parseTimestamp(it.timeStart.orEmpty()) },
                { it.plate },
                { it.id },
            ),
        )
    }
}
