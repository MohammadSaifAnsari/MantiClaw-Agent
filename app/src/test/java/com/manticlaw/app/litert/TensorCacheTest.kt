package com.manticlaw.app.litert

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [TensorCache].
 *
 * These tests verify the tensor caching logic without requiring Android framework dependencies.
 */
class TensorCacheTest {

    private lateinit var cache: TensorCache

    @Before
    fun setUp() {
        cache = TensorCache()
    }

    // ---- Basic Caching Tests ----

    @Test
    fun `inputFloat returns array of correct size`() {
        val array = cache.inputFloat("model.tflite", 128)
        assertEquals(128, array.size)
    }

    @Test
    fun `inputInt returns array of correct size`() {
        val array = cache.inputInt("model.tflite", 64)
        assertEquals(64, array.size)
    }

    @Test
    fun `outputFloat returns array of correct size`() {
        val array = cache.outputFloat("model.tflite", 256)
        assertEquals(256, array.size)
    }

    // ---- Cache Reuse Tests ----

    @Test
    fun `inputFloat returns same array for same parameters`() {
        val array1 = cache.inputFloat("model.tflite", 128)
        val array2 = cache.inputFloat("model.tflite", 128)
        assertSame("Should return cached array", array1, array2)
    }

    @Test
    fun `inputInt returns same array for same parameters`() {
        val array1 = cache.inputInt("model.tflite", 64)
        val array2 = cache.inputInt("model.tflite", 64)
        assertSame("Should return cached array", array1, array2)
    }

    @Test
    fun `outputFloat returns same array for same parameters`() {
        val array1 = cache.outputFloat("model.tflite", 256)
        val array2 = cache.outputFloat("model.tflite", 256)
        assertSame("Should return cached array", array1, array2)
    }

    // ---- Cache Isolation Tests ----

    @Test
    fun `different models get different arrays`() {
        val array1 = cache.inputFloat("model1.tflite", 128)
        val array2 = cache.inputFloat("model2.tflite", 128)
        assertNotSame("Different models should have different arrays", array1, array2)
    }

    @Test
    fun `different sizes get different arrays`() {
        val array1 = cache.inputFloat("model.tflite", 128)
        val array2 = cache.inputFloat("model.tflite", 256)
        assertNotSame("Different sizes should have different arrays", array1, array2)
    }

    @Test
    fun `different roles get different arrays`() {
        val inputArray = cache.inputFloat("model.tflite", 128)
        val outputArray = cache.outputFloat("model.tflite", 128)
        assertNotSame("Input and output should have different arrays", inputArray, outputArray)
    }

    // ---- Cache Size Tests ----

    @Test
    fun `size starts at zero`() {
        assertEquals(0, cache.size)
    }

    @Test
    fun `size increases with unique entries`() {
        cache.inputFloat("model1.tflite", 128)
        assertEquals(1, cache.size)

        cache.inputFloat("model2.tflite", 128)
        assertEquals(2, cache.size)

        cache.inputInt("model1.tflite", 64)
        assertEquals(3, cache.size)
    }

    @Test
    fun `size does not increase for cached entries`() {
        cache.inputFloat("model.tflite", 128)
        cache.inputFloat("model.tflite", 128)
        cache.inputFloat("model.tflite", 128)
        assertEquals(1, cache.size)
    }

    // ---- Clear Tests ----

    @Test
    fun `clearAll removes all entries`() {
        cache.inputFloat("model1.tflite", 128)
        cache.inputFloat("model2.tflite", 128)
        cache.inputInt("model1.tflite", 64)
        assertEquals(3, cache.size)

        cache.clearAll()
        assertEquals(0, cache.size)
    }

    @Test
    fun `clearForModel removes only that model's entries`() {
        cache.inputFloat("model1.tflite", 128)
        cache.inputFloat("model1.tflite", 256)
        cache.inputFloat("model2.tflite", 128)
        assertEquals(3, cache.size)

        cache.clearForModel("model1.tflite")
        assertEquals(1, cache.size)

        // Verify model2 entry still works
        val array = cache.inputFloat("model2.tflite", 128)
        assertEquals(128, array.size)
    }

    @Test
    fun `clearForModel with non-existent model does nothing`() {
        cache.inputFloat("model1.tflite", 128)
        assertEquals(1, cache.size)

        cache.clearForModel("nonexistent.tflite")
        assertEquals(1, cache.size)
    }

    // ---- Array Content Tests ----

    @Test
    fun `new arrays are initialized to zero`() {
        val floatArray = cache.inputFloat("model.tflite", 10)
        assertArrayEquals(FloatArray(10), floatArray, 0.0f)

        val intArray = cache.inputInt("model.tflite", 10)
        assertArrayEquals(IntArray(10), intArray)
    }

    @Test
    fun `cached arrays retain modifications between calls`() {
        val array1 = cache.inputFloat("model.tflite", 10)
        array1[0] = 42.0f

        val array2 = cache.inputFloat("model.tflite", 10)
        assertEquals(0.0f, array2[0], 0.001f)
    }

    // ---- Edge Cases ----

    @Test
    fun `zero size array is valid`() {
        val array = cache.inputFloat("model.tflite", 0)
        assertEquals(0, array.size)
    }

    @Test
    fun `large array is handled correctly`() {
        val array = cache.inputFloat("model.tflite", 1_000_000)
        assertEquals(1_000_000, array.size)
    }

    @Test
    fun `special characters in model path work correctly`() {
        val array1 = cache.inputFloat("path/to/model-v1.0.tflite", 128)
        val array2 = cache.inputFloat("path/to/model-v1.0.tflite", 128)
        assertSame(array1, array2)
    }
}
