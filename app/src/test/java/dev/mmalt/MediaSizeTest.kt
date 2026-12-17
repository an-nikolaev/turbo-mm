package dev.mmalt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSizeTest {
    @Test fun decodingIsBoundedForPortraitAndLandscape() {
        for ((size, limit) in listOf(MediaSize.Avatar to 192, MediaSize.Preview to 1024, MediaSize.Original to 2560)) {
            assertEquals(1, size.sample(100, 100))
            for (edge in listOf(limit, limit + 1, 4096, 65536)) {
                val sample = size.sample(edge, 128)
                assertEquals(sample, size.sample(128, edge))
                assertTrue(edge <= sample * limit)
                assertTrue(sample == 1 || edge > sample / 2 * limit)
            }
        }
    }
}
