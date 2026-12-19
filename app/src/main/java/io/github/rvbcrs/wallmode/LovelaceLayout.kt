package io.github.rvbcrs.wallmode

import org.json.JSONArray
import org.json.JSONObject

/** The first view of a Home Assistant dashboard, reduced to what the native screen can draw. */
internal data class DashLayout(val maxColumns: Int, val sections: List<DashSection>) {
    /** Tile entities to subscribe to (calendars are read over REST, cameras on demand). */
    val tileEntityIds: Set<String> by lazy {
        fun collect(cards: List<DashCard>): List<String> = cards.flatMap { card ->
            when (card) {
                is DashCard.Tile -> listOf(card.entity)
                is DashCard.Container -> collect(card.cards)
                else -> emptyList()
            }
        }
        sections.flatMap { collect(it.cards) }.toSet()
    }
}

/** One section: [columnSpan] of the view's columns, its cards flowing in a 12-column grid. */
internal data class DashSection(val columnSpan: Int, val cards: List<DashCard>)

internal sealed class DashCard {
    /** Width inside the section's 12-column grid. */
    abstract val columns: Int
    /** Height in HA grid rows; null = natural height. */
    abstract val rows: Int?

    data class Clock(override val columns: Int = 12, override val rows: Int? = null) : DashCard()
    /** [view]: the card's `initial_view` (HA's default is `dayGridMonth`). */
    data class Calendar(val entities: List<String>, val title: String?, val view: String = "dayGridMonth",
                        override val columns: Int = 12, override val rows: Int? = null) : DashCard()
    /** [brightness]: the tile has HA's `light-brightness` feature, drawn as a brightness bar. */
    data class Tile(val entity: String, val name: String?, val brightness: Boolean,
                    override val columns: Int = 6, override val rows: Int? = null) : DashCard()
    data class Heading(val text: String, override val columns: Int = 12, override val rows: Int? = null) : DashCard()
    data class Camera(val entity: String, override val columns: Int = 12, override val rows: Int? = null) : DashCard()
    /** Stacks and grids: [cards] in rows of [perRow]. */
    data class Container(val cards: List<DashCard>, val perRow: Int,
                         override val columns: Int = 12, override val rows: Int? = null) : DashCard()
    data class Unsupported(val type: String, override val columns: Int = 12, override val rows: Int? = null) : DashCard()
}

/** Parses `lovelace/config` results. Pure, so the layout rules are unit-tested. */
internal object LovelaceLayout {
    private const val GRID = 12
    private const val HA_MAX_COLUMNS = 4
    private const val MASONRY_COLUMNS = 3

    /** The first view as a [DashLayout]; null for strategy (auto-generated) dashboards or no views. */
    fun parse(config: JSONObject): DashLayout? {
        val view = config.optJSONArray("views")?.optJSONObject(0) ?: return null
        val type = view.optString("type")
        if (type == "sections" || view.has("sections")) {
            val maxColumns = view.optInt("max_columns", HA_MAX_COLUMNS).coerceIn(1, GRID)
            val sections = objects(view.optJSONArray("sections")).map { section ->
                DashSection(section.optInt("column_span", 1).coerceIn(1, maxColumns), cards(section.optJSONArray("cards")))
            }
            return DashLayout(maxColumns, sections)
        }
        val cards = cards(view.optJSONArray("cards"))
        if (type == "panel") return DashLayout(1, listOf(DashSection(1, cards.take(1))))
        if (cards.isEmpty()) return DashLayout(1, emptyList())
        // ponytail: masonry is cut into equal runs, not balanced by card height like HA does.
        val perSection = (cards.size + MASONRY_COLUMNS - 1) / MASONRY_COLUMNS
        val sections = cards.chunked(perSection).map { DashSection(1, it) }
        return DashLayout(sections.size, sections)
    }

    private fun cards(array: JSONArray?): List<DashCard> = objects(array).map(::card)

    private fun card(json: JSONObject): DashCard {
        val grid = json.optJSONObject("grid_options")
        val rows = grid?.opt("rows")?.let { (it as? Number)?.toInt()?.coerceAtLeast(1) }
        fun width(default: Int): Int = when (val value = grid?.opt("columns")) {
            "full" -> GRID
            is Number -> value.toInt().coerceIn(1, GRID)
            else -> default
        }
        val entity = json.optString("entity")
        return when (val type = json.optString("type")) {
            "clock" -> DashCard.Clock(width(GRID), rows)
            "calendar" -> DashCard.Calendar(calendarEntities(json.optJSONArray("entities")),
                json.optString("title").ifBlank { null }, json.optString("initial_view").ifBlank { "dayGridMonth" }, width(GRID), rows)
            "tile" -> if (entity.isEmpty()) DashCard.Unsupported(type, width(GRID), rows)
                else hasBrightness(json.optJSONArray("features")).let { brightness ->
                    // HA's tile is one grid row, plus one for the brightness bar.
                    DashCard.Tile(entity, json.opt("name") as? String, brightness, width(6), rows ?: if (brightness) 2 else 1)
                }
            "heading" -> DashCard.Heading(json.optString("heading"), width(GRID), rows)
            "picture-entity", "picture-glance" -> {
                val camera = json.optString("camera_image").ifEmpty { entity }
                if (camera.startsWith("camera.")) DashCard.Camera(camera, width(GRID), rows)
                else DashCard.Unsupported(type, width(GRID), rows)
            }
            "vertical-stack", "horizontal-stack", "grid" -> {
                val children = cards(json.optJSONArray("cards"))
                val perRow = when (type) {
                    "vertical-stack" -> 1
                    "horizontal-stack" -> children.size.coerceAtLeast(1)
                    else -> json.optInt("columns", 3).coerceIn(1, GRID)
                }
                DashCard.Container(children, perRow, width(GRID), rows)
            }
            else -> DashCard.Unsupported(type, width(GRID), rows)
        }
    }

    private fun calendarEntities(array: JSONArray?): List<String> = (0 until (array?.length() ?: 0)).mapNotNull { i ->
        when (val item = array!!.opt(i)) {
            is String -> item
            is JSONObject -> item.optString("entity").ifEmpty { null }
            else -> null
        }
    }

    private fun hasBrightness(features: JSONArray?): Boolean =
        objects(features).any { it.optString("type") == "light-brightness" }

    private fun objects(array: JSONArray?): List<JSONObject> =
        (0 until (array?.length() ?: 0)).mapNotNull { array!!.optJSONObject(it) }
}
