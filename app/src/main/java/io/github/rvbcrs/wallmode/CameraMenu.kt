package io.github.rvbcrs.wallmode

import org.json.JSONArray
import org.json.JSONObject

/**
 * A Home Assistant camera as the camera menu keeps it. It appears in the menu when [shown]; [stream] is
 * the `rtsp://` address it plays fullscreen, or empty for refreshing snapshots of [entity].
 */
internal data class MenuCamera(
    val entity: String,
    val name: String,
    val stream: String = "",
    val shown: Boolean = false
) {
    // The address can carry the camera's password: keep it out of logs and crash reports.
    override fun toString() = "MenuCamera($entity, shown=$shown)"
}

/** The list behind [CameraMenuView]: how it is stored, filled from Home Assistant and edited. */
internal object CameraMenu {
    fun parse(json: String): List<MenuCamera> = runCatching {
        JSONArray(json).objects().map {
            MenuCamera(it.getString("entity"), it.getString("name"), it.optString("stream"), it.optBoolean("shown"))
        }
    }.getOrDefault(emptyList())

    fun toJson(cameras: List<MenuCamera>): String = JSONArray().apply {
        cameras.forEach {
            put(JSONObject().put("entity", it.entity).put("name", it.name).put("stream", it.stream).put("shown", it.shown))
        }
    }.toString()

    /** The reachable cameras in an `api/states` answer, by name; none are shown yet. */
    fun fromStates(json: String): List<MenuCamera> = runCatching {
        JSONArray(json).objects()
            .filter { MqttContract.CAMERA_ENTITY_ID.matches(it.optString("entity_id")) && it.optString("state") != "unavailable" }
            .map {
                val entity = it.getString("entity_id")
                MenuCamera(entity, it.optJSONObject("attributes")?.optString("friendly_name").orEmpty().ifBlank { entity })
            }
            .sortedBy { it.name.lowercase() }
    }.getOrDefault(emptyList())

    /** [saved] in its own order (also those Home Assistant does not report now), then the rest of [found]. */
    fun merge(saved: List<MenuCamera>, found: List<MenuCamera>): List<MenuCamera> {
        val known = saved.mapTo(HashSet()) { it.entity }
        return saved + found.filter { it.entity !in known }
    }

    /** The cameras worth storing: an unticked one keeps its address, but without one there is nothing to keep. */
    fun kept(cameras: List<MenuCamera>) = cameras.filter { it.shown || it.stream.isNotEmpty() }

    /**
     * Reads the browser panel's rows (`entity_0`, `show_0`, `name_0`, `stream_0`, `clear_0`, …). An empty
     * address keeps the saved one, because the panel never shows it. Throws with a message for the user.
     */
    fun fromForm(params: Map<String, String>, saved: List<MenuCamera>): List<MenuCamera> {
        val old = saved.associateBy { it.entity }
        val rows = generateSequence(0) { it + 1 }.takeWhile { "entity_$it" in params }.map { i ->
            val entity = params.getValue("entity_$i")
            require(MqttContract.CAMERA_ENTITY_ID.matches(entity)) { "Choose cameras from the list" }
            val name = params["name_$i"].orEmpty().trim().take(MAX_NAME_LENGTH).ifEmpty { old[entity]?.name ?: entity }
            val address = params["stream_$i"].orEmpty().trim()
            require(address.isEmpty() || MqttContract.isRtspUrl(address)) { "$name: enter an rtsp:// address" }
            val stream = when {
                address.isNotEmpty() -> address
                params["clear_$i"] == "on" -> ""
                else -> old[entity]?.stream.orEmpty()
            }
            MenuCamera(entity, name, stream, params["show_$i"] == "on")
        }
        return kept(rows.toList())
    }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)

    const val MAX_NAME_LENGTH = 60
}
