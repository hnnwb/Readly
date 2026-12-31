package app.yuyue.reader

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageCurlHardwareSnapshotTest {
    @Test
    fun packsRowsWithoutLeakingAlignmentPaddingOrIgnoringBufferOffset() {
        val width = 3
        val height = 3
        val rowBytes = width * 4
        val rowStride = rowBytes + 4
        val sourceOffset = 5
        val pixels = ByteArray(rowBytes * height) { index -> (index + 1).toByte() }
        val source = ByteBuffer.allocate(sourceOffset + rowStride * (height - 1) + rowBytes)
        repeat(height) { row ->
            repeat(rowBytes) { column ->
                source.put(sourceOffset + row * rowStride + column, pixels[row * rowBytes + column])
            }
            if (row < height - 1) {
                repeat(rowStride - rowBytes) { padding ->
                    source.put(sourceOffset + row * rowStride + rowBytes + padding, 0x7F.toByte())
                }
            }
        }
        source.position(sourceOffset)
        val destination = ByteBuffer.allocateDirect(rowBytes * height)

        assertTrue(copyPageCurlSnapshotRows(source, destination, width, height, rowStride))
        val copied = ByteArray(destination.remaining()).also(destination::get)
        assertEquals(rowBytes * height, copied.size)
        assertArrayEquals(pixels, copied)
    }

    @Test
    fun rejectsAnInvalidStrideOrIncompleteSourceRows() {
        val source = ByteBuffer.allocate(15)
        val destination = ByteBuffer.allocate(16)

        assertFalse(copyPageCurlSnapshotRows(source, destination, 2, 2, 7))
        assertFalse(copyPageCurlSnapshotRows(source, destination, 2, 2, 8))
    }
}
