package io.github.rvbcrs.wallmode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LovelaceLayoutTest {
    /** The frame's `wallmode-frame` dashboard as Home Assistant returned it on 2026-12-18. */
    private val frameDashboard = """
        {"views":[{"title":"Woonkamer","path":"home","type":"sections","max_columns":3,"sections":[
          {"type":"grid","column_span":2,"cards":[
            {"type":"heading","heading":"Agenda","icon":"mdi:calendar"},
            {"type":"calendar","initial_view":"listWeek","entities":["calendar.family","calendar.prive","calendar.werk","calendar.aupair","calendar.verbouwing","calendar.afvalbeheer_circulus"],"grid_options":{"columns":"full"}}]},
          {"type":"grid","cards":[
            {"type":"heading","heading":"Woonkamer","icon":"mdi:sofa"},
            {"type":"tile","entity":"light.woonkamer_lampen_2","name":"Alle lampen","features":[{"type":"light-brightness"}],"grid_options":{"columns":12}},
            {"type":"tile","entity":"light.extended_color_light_2","name":"Spot 1","grid_options":{"columns":6}},
            {"type":"tile","entity":"light.woonkamer_tussenstuk_2","name":"Spot 2","grid_options":{"columns":6}},
            {"type":"tile","entity":"light.woonkamer_ledstrip","name":"Ledstrip","grid_options":{"columns":6}},
            {"type":"tile","entity":"light.woonkamer_ledstrip_nieuw","name":"Ledstrip tussenstuk","grid_options":{"columns":6}},
            {"type":"tile","entity":"light.woonkamer_tussenstuk_spot_1","name":"Tussenstuk 1","grid_options":{"columns":4}},
            {"type":"tile","entity":"light.woonkamer_tussenstuk_spot_2","name":"Tussenstuk 2","grid_options":{"columns":4}},
            {"type":"tile","entity":"light.woonkamer_tussenstuk_spot_3","name":"Tussenstuk 3","grid_options":{"columns":4}},
            {"type":"tile","entity":"light.woonkamer_bol_1_zigbee","name":"Bol","grid_options":{"columns":6}}]}]}]}
    """

    private fun parse(json: String) = LovelaceLayout.parse(JSONObject(json))

    /** A sections view with one section holding [cards] (JSON array body). */
    private fun cardsOf(cards: String) = parse("""{"views":[{"type":"sections","sections":[{"type":"grid","cards":[$cards]}]}]}""")!!
        .sections.single().cards

    @Test
    fun parsesFrameDashboard() {
        val layout = parse(frameDashboard)!!
        assertEquals(3, layout.maxColumns)
        assertEquals(listOf(2, 1), layout.sections.map { it.columnSpan })

        val agenda = layout.sections[0].cards
        assertEquals("Agenda", (agenda[0] as DashCard.Heading).text)
        val calendar = agenda[1] as DashCard.Calendar
        assertEquals(6, calendar.entities.size)
        assertEquals(12, calendar.columns)

        val lights = layout.sections[1].cards
        assertEquals(10, lights.size)
        val all = lights[1] as DashCard.Tile
        assertEquals("light.woonkamer_lampen_2", all.entity)
        assertEquals("Alle lampen", all.name)
        assertTrue(all.brightness)
        assertEquals(12, all.columns)
        val spot = lights[2] as DashCard.Tile
        assertEquals(false, spot.brightness)
        assertEquals(6, spot.columns)
        assertEquals(4, (lights[6] as DashCard.Tile).columns)
        assertEquals(9, layout.tileEntityIds.size)
    }

    @Test
    fun defaultsWithoutGridOptions() {
        val cards = cardsOf("""
            {"type":"tile","entity":"light.a"},
            {"type":"heading","heading":"H"},
            {"type":"calendar","entities":["calendar.a"]},
            {"type":"clock"},
            {"type":"picture-entity","entity":"camera.a"},
            {"type":"tile","entity":"light.b","grid_options":{"rows":3}},
            {"type":"tile","entity":"light.c","grid_options":{"rows":"auto","columns":20}}
        """)
        assertEquals(listOf(6, 12, 12, 12, 12, 6, 12), cards.map { it.columns })
        assertEquals(listOf(1, null, null, null, null, 3, 1), cards.map { it.rows })
    }

    @Test
    fun tileWithBrightnessFeatureIsTwoRows() {
        val cards = cardsOf("""
            {"type":"tile","entity":"light.a","features":[{"type":"light-brightness"}]},
            {"type":"tile","entity":"light.b","features":[{"type":"light-brightness"}],"grid_options":{"rows":3}}
        """)
        assertEquals(listOf(2, 3), cards.map { it.rows })
    }

    @Test
    fun nestedStacks() {
        val cards = cardsOf("""
            {"type":"vertical-stack","cards":[{"type":"tile","entity":"light.a"},{"type":"tile","entity":"light.b"}]},
            {"type":"horizontal-stack","cards":[{"type":"tile","entity":"switch.a"},{"type":"clock"},{"type":"heading","heading":"x"}]},
            {"type":"grid","columns":2,"cards":[{"type":"tile","entity":"fan.a"}]},
            {"type":"grid","cards":[{"type":"grid","cards":[{"type":"tile","entity":"scene.a"}]}]}
        """)
        assertEquals(listOf(1, 3, 2, 3), cards.map { (it as DashCard.Container).perRow })
        assertEquals(12, cards[0].columns)
        val layout = parse("""{"views":[{"type":"sections","sections":[{"cards":[${"""
            {"type":"vertical-stack","cards":[{"type":"tile","entity":"light.a"}]},
            {"type":"grid","cards":[{"type":"grid","cards":[{"type":"tile","entity":"scene.a"}]}]}
        """}]}]}]}""")!!
        assertEquals(setOf("light.a", "scene.a"), layout.tileEntityIds)
    }

    @Test
    fun cameraCards() {
        val cards = cardsOf("""
            {"type":"picture-entity","entity":"camera.x"},
            {"type":"picture-glance","camera_image":"camera.y","entities":[]},
            {"type":"picture-glance","entity":"camera.z","entities":[]},
            {"type":"picture-entity","entity":"light.x"}
        """)
        assertEquals("camera.x", (cards[0] as DashCard.Camera).entity)
        assertEquals("camera.y", (cards[1] as DashCard.Camera).entity)
        assertEquals("camera.z", (cards[2] as DashCard.Camera).entity)
        assertEquals("picture-entity", (cards[3] as DashCard.Unsupported).type)
    }

    @Test
    fun masonrySplitsIntoThree() {
        val tiles = (1..7).joinToString(",") { """{"type":"tile","entity":"light.l$it"}""" }
        val masonry = parse("""{"views":[{"cards":[$tiles]}]}""")!!
        assertEquals(3, masonry.maxColumns)
        assertEquals(listOf(3, 3, 1), masonry.sections.map { it.cards.size })
        assertEquals(listOf(1, 1, 1), masonry.sections.map { it.columnSpan })

        val panel = parse("""{"views":[{"type":"panel","cards":[{"type":"clock"},{"type":"tile","entity":"light.a"}]}]}""")!!
        assertEquals(1, panel.maxColumns)
        assertEquals(listOf(DashCard.Clock::class), panel.sections.single().cards.map { it::class })
    }

    @Test
    fun unknownAndCustomTypes() {
        val cards = cardsOf("""{"type":"custom:mushroom-light-card","entity":"light.a"},{"type":"weather-forecast","entity":"weather.a"},{"entity":"light.a"}""")
        assertEquals(listOf("custom:mushroom-light-card", "weather-forecast", ""), cards.map { (it as DashCard.Unsupported).type })
    }

    @Test
    fun strategyAndEmpty() {
        assertNull(parse("""{"strategy":{"type":"original-states"}}"""))
        assertNull(parse("""{"views":[]}"""))
    }

    @Test
    fun calendarEntitiesAsObjects() {
        val calendar = cardsOf("""{"type":"calendar","title":"Thuis","entities":[{"entity":"calendar.a"},"calendar.b",{"name":"x"}]}""")
            .single() as DashCard.Calendar
        assertEquals(listOf("calendar.a", "calendar.b"), calendar.entities)
        assertEquals("Thuis", calendar.title)
    }

    @Test
    fun calendarViewDefaultsToHaMonth() {
        val cards = cardsOf("""
            {"type":"calendar","entities":["calendar.a"],"initial_view":"listWeek"},
            {"type":"calendar","entities":["calendar.a"]}
        """)
        assertEquals(listOf("listWeek", "dayGridMonth"), cards.map { (it as DashCard.Calendar).view })
    }

    @Test
    fun tileNameObjectIgnored() {
        val tile = cardsOf("""{"type":"tile","entity":"light.a","name":{"type":"entity"}}""").single() as DashCard.Tile
        assertNull(tile.name)
    }

    @Test
    fun sectionsDefaultToFourColumnsAndSpanOne() {
        val layout = parse("""{"views":[{"type":"sections","sections":[{"cards":[]},{"column_span":9,"cards":[]}]}]}""")!!
        assertEquals(4, layout.maxColumns)
        assertEquals(listOf(1, 4), layout.sections.map { it.columnSpan })
    }
}
