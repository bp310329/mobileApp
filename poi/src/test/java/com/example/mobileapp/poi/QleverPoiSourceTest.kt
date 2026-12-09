package com.example.mobileapp.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class QleverPoiSourceTest {

    private fun query(stage: PoiSearchStage, inner: Int = 5_800, limit: Int? = 150) =
        QleverPoiSource.buildQuery(50.08, 14.42, stage.rules, 10_800, inner, limit)

    @Test
    fun queryGroupsSimpleRulesByKeyAndKeepsConditionalOnes() {
        val q = query(PoiSearchStage.MAIN_AND_NATURE)
        assertTrue(q, q.contains("""<https://www.openstreetmap.org/wiki/Key:historic> ?v . VALUES ?v { "castle" "palace" "fort" }"""))
        assertTrue(q, q.contains("""{ ?osm <https://www.openstreetmap.org/wiki/Key:heritage> "1" }"""))
        assertTrue(
            q,
            q.contains(
                """{ ?osm <https://www.openstreetmap.org/wiki/Key:man_made> "tower" ; """ +
                    """<https://www.openstreetmap.org/wiki/Key:tower:type> "observation" }"""
            ),
        )
        assertTrue(q, q.contains("""FILTER (geof:metricDistance(?wkt, "POINT(14.420000 50.080000)"^^geo:wktLiteral) <= 10800)"""))
        assertTrue(q, q.contains("FILTER (?d > 5800 && ?d <= 10800)"))
        assertTrue(q, q.contains("ORDER BY RAND() LIMIT 150"))
    }

    @Test
    fun queryWithoutInnerRadiusOrLimit() {
        val q = query(PoiSearchStage.LOCAL, inner = 0, limit = null)
        assertTrue(q, q.contains("FILTER (?d <= 10800)"))
        assertFalse(q, q.contains("LIMIT"))
    }

    @Test
    fun parsesWktPoints() {
        assertEquals(14.389339 to 50.087267, QleverPoiSource.parsePoint("POINT(14.389339 50.087267)"))
        assertEquals(-56.0 to 4.0, QleverPoiSource.parsePoint(" Point(-56 4) "))
        assertNull(QleverPoiSource.parsePoint("POLYGON((1 2,3 4,5 6,1 2))"))
        assertNull(QleverPoiSource.parsePoint("POINT(1)"))
    }

    /** Writes the queries of all stages to build/qlever-queries, for trying them on the endpoint. */
    @Test
    fun dumpStageQueries() {
        val dir = File("build/qlever-queries").apply { mkdirs() }
        PoiSearchStage.entries.forEach { File(dir, "stage${it.number}.rq").writeText(query(it)) }
    }
}
