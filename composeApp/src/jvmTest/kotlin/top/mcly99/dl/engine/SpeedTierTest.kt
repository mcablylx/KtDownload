package top.mcly99.dl.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeedTierTest {

    @Test
    fun tiers_map_to_expected_ceilings() {
        assertEquals(512, SpeedTier.ceiling(SpeedTier.STANDARD))
        assertEquals(1024, SpeedTier.ceiling(SpeedTier.BOOST))
        assertEquals(3000, SpeedTier.ceiling(SpeedTier.OVERLOAD))
    }

    @Test
    fun normalize_clamps_out_of_range_to_valid_tiers() {
        assertEquals(SpeedTier.STANDARD, SpeedTier.normalize(-10))
        assertEquals(SpeedTier.STANDARD, SpeedTier.normalize(0))
        assertEquals(SpeedTier.BOOST, SpeedTier.normalize(1))
        assertEquals(SpeedTier.OVERLOAD, SpeedTier.normalize(2))
        assertEquals(SpeedTier.OVERLOAD, SpeedTier.normalize(99))
    }

    @Test
    fun clamp_only_lowers_values_above_the_ceiling() {
        assertEquals(512, SpeedTier.clamp(1024, SpeedTier.STANDARD))
        assertEquals(8, SpeedTier.clamp(8, SpeedTier.STANDARD))
        assertEquals(1024, SpeedTier.clamp(2048, SpeedTier.BOOST))
        assertEquals(3000, SpeedTier.clamp(5000, SpeedTier.OVERLOAD))
        assertEquals(0, SpeedTier.clamp(0, SpeedTier.STANDARD))
        assertEquals(-1, SpeedTier.clamp(-1, SpeedTier.OVERLOAD))
    }

    @Test
    fun visible_presets_follow_current_tier_ceiling() {
        val standard = SpeedTier.visiblePresets(SpeedTier.STANDARD)
        assertEquals(512, standard.last())
        assertFalse(1024 in standard)
        assertTrue(standard.containsAll(listOf(1, 2, 4, 8, 16, 32, 64, 128, 256, 512)))

        val boost = SpeedTier.visiblePresets(SpeedTier.BOOST)
        assertEquals(1024, boost.last())
        assertFalse(2048 in boost)
        assertFalse(3000 in boost)

        val overload = SpeedTier.visiblePresets(SpeedTier.OVERLOAD)
        assertEquals(3000, overload.last())
        assertEquals(SpeedTier.PRESETS, overload)
    }

    @Test
    fun presets_are_sorted_and_positive() {
        assertTrue(SpeedTier.PRESETS.zipWithNext().all { (a, b) -> a < b })
        assertTrue(SpeedTier.PRESETS.all { it > 0 && it <= SpeedTier.OVERLOAD_CEILING })
    }
}
