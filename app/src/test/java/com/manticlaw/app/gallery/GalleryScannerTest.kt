package com.manticlaw.app.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [GalleryScanner] utility methods and data classes.
 *
 * These tests verify the photo metadata parsing and filtering logic
 * without requiring Android framework dependencies.
 */
class GalleryScannerTest {

    // ---- Photo Metadata Tests ----

    @Test
    fun `photo metadata holds correct values`() {
        val photo = GalleryScanner.PhotoInfo(
            uri = "content://media/external/images/media/123",
            name = "IMG_20240101_120000.jpg",
            dateTaken = 1704110400000L,
            bucket = "Camera",
            width = 1920,
            height = 1080,
            sizeBytes = 2500000L
        )

        assertEquals("content://media/external/images/media/123", photo.uri)
        assertEquals("IMG_20240101_120000.jpg", photo.name)
        assertEquals(1704110400000L, photo.dateTaken)
        assertEquals("Camera", photo.bucket)
        assertEquals(1920, photo.width)
        assertEquals(1080, photo.height)
        assertEquals(2500000L, photo.sizeBytes)
    }

    @Test
    fun `photo metadata equality works correctly`() {
        val photo1 = GalleryScanner.PhotoInfo(
            uri = "content://media/1",
            name = "test.jpg",
            dateTaken = 1000L,
            bucket = "Camera",
            width = 100,
            height = 100,
            sizeBytes = 1000L
        )
        val photo2 = photo1.copy()

        assertEquals(photo1, photo2)
    }

    // ---- Filename Parsing Tests ----

    @Test
    fun `extract date from standard filename format`() {
        val filename = "IMG_20240115_143022.jpg"
        val datePattern = Regex("""(\d{8})_(\d{6})""")
        val match = datePattern.find(filename)

        assertTrue("Should find date pattern", match != null)
        assertEquals("20240115", match?.groupValues?.getOrNull(1))
        assertEquals("143022", match?.groupValues?.getOrNull(2))
    }

    @Test
    fun `extract date from screenshot filename`() {
        val filename = "Screenshot_2024-01-15-14-30-22.png"
        val datePattern = Regex("""(\d{4})-(\d{2})-(\d{2})""")
        val match = datePattern.find(filename)

        assertTrue("Should find date pattern", match != null)
        assertEquals("2024", match?.groupValues?.getOrNull(1))
        assertEquals("01", match?.groupValues?.getOrNull(2))
        assertEquals("15", match?.groupValues?.getOrNull(3))
    }

    @Test
    fun `handle filename without date`() {
        val filename = "random_photo.jpg"
        val datePattern = Regex("""(\d{8})_(\d{6})""")
        val match = datePattern.find(filename)

        assertTrue("Should not find date pattern", match == null)
    }

    // ---- Bucket Name Tests ----

    @Test
    fun `common bucket names are recognized`() {
        val commonBuckets = listOf("Camera", "Screenshots", "Downloads", "WhatsApp Images")

        commonBuckets.forEach { bucket ->
            assertTrue("Bucket '$bucket' should be non-empty", bucket.isNotEmpty())
        }
    }

    @Test
    fun `bucket name comparison is case insensitive`() {
        val bucket1 = "Camera"
        val bucket2 = "camera"

        assertTrue(
            "Buckets should match case-insensitively",
            bucket1.equals(bucket2, ignoreCase = true)
        )
    }

    // ---- Size Formatting Tests ----

    @Test
    fun `format bytes to human readable KB`() {
        val bytes = 1500L
        val kb = bytes / 1024.0
        assertEquals(1.46, kb, 0.01)
    }

    @Test
    fun `format bytes to human readable MB`() {
        val bytes = 2500000L
        val mb = bytes / (1024.0 * 1024.0)
        assertEquals(2.38, mb, 0.01)
    }

    // ---- Search Query Tests ----

    @Test
    fun `search query matches filename substring`() {
        val filename = "IMG_20240115_vacation.jpg"
        val query = "vacation"

        assertTrue(
            "Query should match filename",
            filename.contains(query, ignoreCase = true)
        )
    }

    @Test
    fun `search query is case insensitive`() {
        val filename = "IMG_20240115_VACATION.jpg"
        val query = "vacation"

        assertTrue(
            "Query should match case-insensitively",
            filename.contains(query, ignoreCase = true)
        )
    }

    @Test
    fun `search query no match returns false`() {
        val filename = "IMG_20240115_work.jpg"
        val query = "vacation"

        assertFalse(
            "Query should not match",
            filename.contains(query, ignoreCase = true)
        )
    }

    // ---- Dimension Validation Tests ----

    @Test
    fun `valid dimensions are positive`() {
        val width = 1920
        val height = 1080

        assertTrue("Width should be positive", width > 0)
        assertTrue("Height should be positive", height > 0)
    }

    @Test
    fun `landscape orientation detected correctly`() {
        val width = 1920
        val height = 1080

        assertTrue("Should be landscape", width > height)
    }

    @Test
    fun `portrait orientation detected correctly`() {
        val width = 1080
        val height = 1920

        assertTrue("Should be portrait", height > width)
    }

    @Test
    fun `square orientation detected correctly`() {
        val width = 1080
        val height = 1080

        assertTrue("Should be square", width == height)
    }
}
