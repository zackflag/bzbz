package blbl.cat3399.feature.player

import blbl.cat3399.feature.player.engine.VolumeBalanceAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CdnFailoverDataSourceTest {
    @Test
    fun failoverStateClampsPreferredIndexSafely() {
        val state = CdnFailoverState(kind = DebugStreamKind.VIDEO, candidates = emptyList())
        assertEquals(0, state.getPreferredIndex())
        state.prefer(5)
        assertEquals(0, state.getPreferredIndex())
    }

    @Test
    fun volumeBalanceProcessorPassesThroughWhenOffEvenAfterConcurrentToggle() {
        val processor = VolumeBalanceAudioProcessor(level = AudioBalanceLevel.Off)
        processor.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT))
        processor.flush()

        processor.setLevel(AudioBalanceLevel.High)
        processor.setLevel(AudioBalanceLevel.Off)

        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        input.putShort(1000).putShort(-1000).putShort(2000).putShort(-2000)
        input.flip()

        processor.queueInput(input)
        val output = processor.getOutput()
        assertEquals(8, output.remaining())
        assertEquals(1000.toShort(), output.getShort())
        assertEquals((-1000).toShort(), output.getShort())
    }
}
