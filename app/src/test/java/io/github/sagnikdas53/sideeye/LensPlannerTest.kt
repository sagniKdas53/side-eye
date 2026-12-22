package io.github.sagnikdas53.sideeye

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focal lengths come from photos taken with a POCO F5. The ids and sensor sizes are examples. */
class LensPlannerTest {
    private val mainSizes = listOf(PhotoSize(4624, 3468), PhotoSize(4624, 2600), PhotoSize(1920, 1440), PhotoSize(1920, 1080))
    private val wideSizes = listOf(PhotoSize(3264, 2448), PhotoSize(1920, 1440), PhotoSize(1920, 1080))

    private fun main(id: String, access: Access = Access.LISTED) =
        Lens(id, access, isRear = true, takesPhotos = true, 4.68f, 6.5f, 4.9f, mainSizes)
    private fun wide(id: String, access: Access = Access.LISTED) =
        Lens(id, access, isRear = true, takesPhotos = true, 1.65f, 3.6f, 2.7f, wideSizes)
    private fun macro(id: String) =
        Lens(id, Access.HIDDEN, isRear = true, takesPhotos = true, 1.0f, 2.8f, 2.1f, listOf(PhotoSize(1600, 1200)))
    private val front = Lens("1", Access.LISTED, isRear = false, takesPhotos = true, 1.5f, 6.6f, 5f, mainSizes)

    @Test fun picksMainAndWideAndIgnoresMacroAndFront() {
        val pair = LensPlanner.plan(listOf(main("0"), front, wide("2"), macro("3"))).pair!!
        assertEquals("0", pair.main.id)
        assertEquals("2", pair.wide.id)
    }

    @Test fun findsBothLensesInsideACombinedCamera() {
        val parent = main("0").copy(physicalIds = setOf("4", "5"), minZoom = 0.6f)
        val plan = LensPlanner.plan(listOf(parent, main("4", Access.PHYSICAL), wide("5", Access.PHYSICAL)))
        assertEquals(1, plan.combined.size)
        assertEquals("4", plan.combined[0].pair.main.id)
        assertEquals("5", plan.combined[0].pair.wide.id)
        assertEquals("0", plan.zoom?.id)
    }

    @Test fun triesListedCamerasBeforeHiddenOnes() {
        val plan = LensPlanner.plan(listOf(main("7", Access.HIDDEN), wide("2", Access.HIDDEN), main("0")))
        assertEquals(listOf("0" to "2", "7" to "2"), plan.separate.map { it.main.id to it.wide.id })
    }

    @Test fun hasNoPairWhenTheWideLensIsHiddenCompletely() {
        val plan = LensPlanner.plan(listOf(main("0"), front))
        assertNull(plan.pair)
        assertTrue(plan.separate.isEmpty() && plan.combined.isEmpty())
        assertNull(plan.zoom)
    }

    @Test fun matchedSizesAreCommonToBothLenses() {
        val both = PhotoSize(1920, 1440)
        assertEquals(listOf(both to both), PhotoSizes.choices(main("0"), wide("2"), mustMatch = true))
    }

    @Test fun separateSizesStartFullAndFallBack() {
        assertEquals(
            listOf(
                PhotoSize(4624, 3468) to PhotoSize(3264, 2448),
                PhotoSize(1920, 1440) to PhotoSize(1920, 1440),
            ),
            PhotoSizes.choices(main("0"), wide("2"), mustMatch = false),
        )
    }
}
