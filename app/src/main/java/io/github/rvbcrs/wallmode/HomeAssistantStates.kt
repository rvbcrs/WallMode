package io.github.rvbcrs.wallmode

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class EntityState(val entityId: String, val state: String, val attributes: JSONObject) {
    val name: String get() = attributes.optString("friendly_name").ifBlank { entityId }
    val isOn: Boolean get() = state == "on"
    val isAvailable: Boolean get() = state != "unavailable" && state != "unknown"

    /** Light brightness 0..100, or null when the light is off or not dimmable. */
    val brightnessPercent: Int?
        get() = if (!isOn || !attributes.has("brightness") || attributes.isNull("brightness")) null
        else (attributes.optInt("brightness") * 100 / 255.0).roundToInt().coerceIn(1, 100)

    val isDimmable: Boolean
        get() {
            val modes = attributes.optJSONArray("supported_color_modes") ?: return attributes.has("brightness")
            return (0 until modes.length()).any { modes.optString(it) != "onoff" }
        }

    /** The light's current colour as 0xRRGGBB, or null when it reports none. */
    val rgbColor: Int?
        get() {
            val rgb = attributes.optJSONArray("rgb_color") ?: return null
            if (rgb.length() < 3) return null
            return (rgb.optInt(0) shl 16) or (rgb.optInt(1) shl 8) or rgb.optInt(2)
        }

    companion object {
        /** An entity Home Assistant does not report (removed or misspelled): shown as unavailable. */
        fun missing(entityId: String) = EntityState(entityId, "unavailable", JSONObject())
    }
}

/**
 * Mirror of Home Assistant's `subscribe_entities` stream: the first event adds full states ("a"),
 * later events carry compressed diffs ("c": "+" changed values, "-" removed attributes) and
 * removals ("r"). Only touched from one thread.
 */
internal class EntityStateStore {
    private val states = LinkedHashMap<String, EntityState>()

    operator fun get(entityId: String): EntityState? = states[entityId]

    /** Applies one event payload and returns the entity IDs it changed. */
    fun apply(event: JSONObject): Set<String> {
        val changed = LinkedHashSet<String>()
        event.optJSONObject("a")?.let { added ->
            for (id in added.keys()) {
                val compressed = added.optJSONObject(id) ?: continue
                states[id] = EntityState(id, compressed.optString("s"), compressed.optJSONObject("a") ?: JSONObject())
                changed += id
            }
        }
        event.optJSONObject("c")?.let { diffs ->
            for (id in diffs.keys()) {
                val current = states[id] ?: continue
                val diff = diffs.optJSONObject(id) ?: continue
                var state = current.state
                val attributes = JSONObject(current.attributes.toString())
                diff.optJSONObject("+")?.let { plus ->
                    if (plus.has("s")) state = plus.optString("s")
                    plus.optJSONObject("a")?.let { a -> for (key in a.keys()) attributes.put(key, a.get(key)) }
                }
                diff.optJSONObject("-")?.optJSONArray("a")?.let { removed ->
                    for (i in 0 until removed.length()) attributes.remove(removed.optString(i))
                }
                states[id] = EntityState(id, state, attributes)
                changed += id
            }
        }
        event.optJSONArray("r")?.let { removed: JSONArray ->
            for (i in 0 until removed.length()) {
                val id = removed.optString(i)
                if (states.remove(id) != null) changed += id
            }
        }
        return changed
    }
}

internal object EntityIds {
    private val pattern = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")

    /** Parses a comma, space or newline separated list of entity IDs, keeping order and dropping invalid ones. */
    fun parse(raw: String): List<String> =
        raw.split(',', ';', '\n', ' ', '\t').map { it.trim().lowercase() }.filter { pattern.matches(it) }.distinct()
}
