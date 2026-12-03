package dev.noema.app

import dev.noema.agent.ModelUsage
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ChatSystemContractTest {
    @Test fun pcmAttachmentEncodesTheExactSamplesWithoutAFile() {
        val samples = byteArrayOf(1, 2, 3, 4)
        val wav = pcmWave(samples)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        val metadata = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(wav.size - 8, metadata.getInt(4))
        assertEquals(16_000, metadata.getInt(24))
        assertEquals(samples.size, metadata.getInt(40))
        assertArrayEquals(samples, wav.copyOfRange(44, wav.size))
        assertEquals(MaxVoiceBytes + 44, pcmWave(ByteArray(MaxVoiceBytes)).size)
    }

    @Test fun invalidPcmAndPartialTokenReportsRemainExplicit() {
        for (size in listOf(0, 1, MaxVoiceBytes + 2)) assertTrue(runCatching { pcmWave(ByteArray(size)) }.isFailure)
        val reports = listOf(ModelUsage(inputTokens = 12), ModelUsage(inputTokens = 7, outputTokens = 0))
        assertEquals(19L, reports.sumIfComplete { it.inputTokens })
        assertNull(reports.sumIfComplete { it.outputTokens })
        assertNull(emptyList<ModelUsage>().sumIfComplete { it.inputTokens })
    }
}
