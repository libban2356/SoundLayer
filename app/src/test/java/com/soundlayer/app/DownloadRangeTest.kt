package com.soundlayer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadRangeTest {
    @Test
    fun acceptsRequestedRangeAndClampsTheFinalChunk() {
        assertEquals(DownloadRange(500, 999, 1200), DownloadRange.parse("bytes 500-999/1200", 500, 500, 500))
        assertEquals(DownloadRange(1000, 1199, 1200), DownloadRange.parse("bytes 1000-1199/1200", 1000, 500, 200))
        assertEquals(DownloadRange(1000, 1199, 1200), DownloadRange.parse("bytes 1000-1199/1200", 1000, null, null))
    }

    @Test
    fun rejectsWrongOffsetTruncationAndInconsistentLength() {
        assertNull(DownloadRange.parse("bytes 499-998/1200", 500, 500, 500))
        assertNull(DownloadRange.parse("bytes 500-998/1200", 500, 500, 499))
        assertNull(DownloadRange.parse("bytes 500-999/1200", 500, 500, 499))
        assertNull(DownloadRange.parse("bytes 500-1200/1200", 500, null, null))
        assertNull(DownloadRange.parse("bytes 500-999/*", 500, 500, 500))
    }
}
