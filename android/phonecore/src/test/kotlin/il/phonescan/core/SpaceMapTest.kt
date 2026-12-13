package il.phonescan.core

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpaceMapTest {
    /** A 4 x 3 m room, 2.6 m high, in ARCore coordinates (y up): floor y = 0, walls at x = 0/4, z = 0/3. */
    private fun wall(m: SpaceMap, side: Int, n: Int = 4000) {
        val r = java.util.Random(side.toLong())
        repeat(n) {
            val u = r.nextFloat(); val h = r.nextFloat() * 2.6f
            when (side) {
                0 -> m.add(u * 4, h, 0f, 0.8f, 0.2f, 0.2f)
                1 -> m.add(4f, h, u * 3, 0.2f, 0.8f, 0.2f)
                2 -> m.add(u * 4, h, 3f, 0.2f, 0.2f, 0.8f)
                3 -> m.add(0f, h, u * 3, 0.5f, 0.5f, 0.5f)
                else -> m.add(r.nextFloat() * 4, 0f, r.nextFloat() * 3, 0.6f, 0.5f, 0.4f) // floor
            }
        }
    }

    @Test fun coverageGrowsAndGuidesToTheMissingWall() {
        val m = SpaceMap()
        m.setPhone(2f, 1.4f, 1.5f)
        wall(m, 0); wall(m, 1); wall(m, 2); wall(m, 9, 6000)
        val partial = m.coveragePct()
        assertTrue(partial in 50..90, "three walls + floor: $partial")
        val g = m.gapBearing()!!
        assertTrue(abs(abs(g) - PI) < 0.6, "gap towards x = 0 (bearing ~pi): $g")
        wall(m, 3)
        assertTrue(m.coveragePct() >= 95, "closed: ${m.coveragePct()}")
        assertTrue(m.gapBearing() == null)
        val e = m.extent()
        assertTrue(abs(e[0] - 4f) < 0.05f && abs(e[1] - 2.6f) < 0.05f && abs(e[2] - 3f) < 0.05f, e.toList().toString())
        assertTrue(abs(m.footprintM2() - 12.0) < 1.5, "footprint ${m.footprintM2()}")
    }

    @Test fun manyVoxelsStayCompactAndStopAtTheCap() {
        val m = SpaceMap(maxVoxels = 150_000)
        for (a in 0 until 400) for (b in 0 until 500) m.add(a * 0.02f + 0.01f, 0.01f, b * 0.02f + 0.01f, 0.5f, 0.5f, 0.5f)
        assertEquals(150_000, m.size); assertTrue(m.full)
        m.add(0.011f, 0.01f, 0.011f, 1f, 1f, 1f) // an existing voxel still refines
        assertEquals(150_000, m.size)
        assertEquals(150_000 * 6, m.all().size)
    }

    @Test fun nothingIsDroppedAndPlyRoundTrips() {
        val m = SpaceMap()
        m.add(1f, 2f, 3f, 1f, 0f, 0f); m.add(1.001f, 2f, 3f, 0f, 0f, 1f); m.add(5f, 0f, 0f, 0f, 1f, 0f)
        assertEquals(2, m.size)
        assertEquals(12, m.drainNew().size)
        assertEquals(0, m.drainNew().size)
        val f = File.createTempFile("map", ".ply")
        assertEquals(2, m.writePly(f))
        val p = SpaceMap.readPly(f)
        assertEquals(12, p.size)
        val i = if (abs(p[0] - 1f) < 0.01f) 0 else 6
        assertTrue(abs(p[i + 1] + 3f) < 0.01f && abs(p[i + 2] - 2f) < 0.01f, "z up: ${p.toList()}") // (x, -z, y)
        assertTrue(abs(p[i + 3] - 0.5f) < 0.01f && abs(p[i + 5] - 0.5f) < 0.01f, "averaged colour")
    }

    @Test fun movingRestartsCoverageAroundTheNewSpot() {
        val m = SpaceMap()
        m.setPhone(0f, 1.4f, 0f)
        repeat(2000) { m.add(3f, it % 100 * 0.02f, (it / 100) * 0.05f - 0.5f, 1f, 1f, 1f) }
        val before = m.coveragePct()
        assertTrue(m.setPhone(20f, 1.4f, 0f))
        assertTrue(m.coveragePct() < before)
    }
}
