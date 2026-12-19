package com.example.trolyao

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomKwsDebugWavTest {

    @Test
    fun snapshotPcmRingPreservesChronologicalOrderAcrossWrap() {
        val ring = shortArrayOf(40, 50, 10, 20, 30)
        // writePos = 2 means oldest is index 2 -> [10, 20, 30, 40, 50]
        val wrapped = CustomKwsEngine.snapshotPcmRing(ring, writePos = 2, filled = 5)
        assertArrayEquals(shortArrayOf(10, 20, 30, 40, 50), wrapped)

        // Partial fill before wrap
        val partialRing = shortArrayOf(7, 8, 9, 0, 0)
        val partial = CustomKwsEngine.snapshotPcmRing(partialRing, writePos = 3, filled = 3)
        assertArrayEquals(shortArrayOf(7, 8, 9), partial)
    }

    @Test
    fun writeRotatedDebugWavWritesValidPcmHeaderAndCapsFileCount() {
        val tmpDir = createTempDirectory("kws_wav_test").toFile()
        try {
            val samples = shortArrayOf(100, -200, 32767, -32768)
            for (i in 1..7) {
                val f = CustomKwsEngine.writeRotatedDebugWav(
                    dir = tmpDir,
                    samples = samples,
                    intent = "lockdown",
                    nowMs = 1000L + i,
                    maxFiles = 5
                )
                assertTrue(f != null && f.exists())
                // Ensure distinct mtime ordering for deterministic rotation check
                f?.setLastModified(1000L + i)
            }

            val remaining = tmpDir.listFiles()?.sortedBy { it.name } ?: emptyList()
            assertEquals(5, remaining.size)
            assertEquals("kws_1003_lockdown.wav", remaining.first().name)
            assertEquals("kws_1007_lockdown.wav", remaining.last().name)

            val bytes = remaining.last().readBytes()
            assertEquals(44 + samples.size * 2, bytes.size)
            assertEquals("RIFF", String(bytes.copyOfRange(0, 4), Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes.copyOfRange(8, 12), Charsets.US_ASCII))
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(16000, buf.getInt(24))
            assertEquals(100.toShort(), buf.getShort(44))
            assertEquals((-32768).toShort(), buf.getShort(50))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
