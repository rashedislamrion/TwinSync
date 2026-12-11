package com.example.twinsync.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetSelectorTest {

    private val s23Caps = StreamCapsMessage(
        isLowRamDevice = false,
        memoryClassMb = 512,
        hwH264EncoderMaxLongEdge = 3840,
        hwH264EncoderMaxFps = 60,
        hwH264DecoderMaxLongEdge = 3840,
        encoderName = "c2.qti.avc.encoder",
        decoderName = "c2.qti.avc.decoder"
    )

    private val tecnoCaps = StreamCapsMessage(
        isLowRamDevice = true,
        memoryClassMb = 96,
        hwH264EncoderMaxLongEdge = 1280,
        hwH264EncoderMaxFps = 30,
        hwH264DecoderMaxLongEdge = 1920,
        encoderName = "OMX.MTK.VIDEO.ENCODER.AVC",
        decoderName = "OMX.MTK.VIDEO.DECODER.AVC"
    )

    @Test
    fun tecnoHostDefaultsToLiteAndDisallowsSharp() {
        assertEquals(StreamPreset.LITE, PresetSelector.defaultPreset(tecnoCaps, s23Caps))
        assertFalse(PresetSelector.isSharpAllowed(tecnoCaps, s23Caps))
        assertEquals(listOf(StreamPreset.LITE, StreamPreset.ECO), PresetSelector.allowedPresets(tecnoCaps, s23Caps))

        val defaultResolved = PresetSelector.resolve(null, tecnoCaps, s23Caps)
        assertEquals(StreamPreset.LITE, defaultResolved.preset)
        assertEquals(1024, defaultResolved.maxLongEdge)
        assertEquals(24, defaultResolved.fps)
        assertEquals(1400, defaultResolved.bitrateKbps)
        assertEquals(450, PresetSelector.EMERGENCY_MIN_BITRATE_KBPS)
        assertEquals(2800, PresetSelector.maxBitrateForPreset(StreamPreset.LITE, tecnoCaps))
        assertEquals(2800, PresetSelector.maxBitrateForPreset(StreamPreset.AUTO, tecnoCaps))
        assertFalse(defaultResolved.sharpAllowed)

        // Requesting SHARP when host is low-RAM downgrades to ECO
        val downgraded = PresetSelector.resolve(StreamPreset.SHARP, tecnoCaps, s23Caps)
        assertEquals(StreamPreset.ECO, downgraded.preset)
        assertFalse(downgraded.sharpAllowed)
    }

    @Test
    fun s23HostWithTecnoControllerDefaultsToAutoAndAllowsSharpOnHwDecoder() {
        assertEquals(StreamPreset.AUTO, PresetSelector.defaultPreset(s23Caps, tecnoCaps))
        assertTrue(PresetSelector.isSharpAllowed(s23Caps, tecnoCaps))

        val resolved = PresetSelector.resolve(null, s23Caps, tecnoCaps)
        assertEquals(StreamPreset.AUTO, resolved.preset)
        assertEquals(1200, resolved.maxLongEdge)
        assertEquals(30, resolved.fps)
        assertEquals(2800, resolved.bitrateKbps)
        assertTrue(resolved.sharpAllowed)
        assertEquals(5000, PresetSelector.maxBitrateForPreset(StreamPreset.AUTO, s23Caps))
    }

    @Test
    fun bothNormalDevicesDefaultToAutoAndAllowSharp() {
        assertEquals(StreamPreset.AUTO, PresetSelector.defaultPreset(s23Caps, s23Caps))
        assertTrue(PresetSelector.isSharpAllowed(s23Caps, s23Caps))
        assertEquals(
            listOf(StreamPreset.AUTO, StreamPreset.LITE, StreamPreset.ECO, StreamPreset.SHARP),
            PresetSelector.allowedPresets(s23Caps, s23Caps)
        )

        val sharp = PresetSelector.resolve(StreamPreset.SHARP, s23Caps, s23Caps)
        assertEquals(StreamPreset.SHARP, sharp.preset)
        assertEquals(1600, sharp.maxLongEdge)
        assertEquals(30, sharp.fps)
        assertEquals(3000, sharp.bitrateKbps)
        assertTrue(sharp.sharpAllowed)
    }

    @Test
    fun clampsResolutionFpsAndScalesBitrateByBothSidesCaps() {
        val weakHost = s23Caps.copy(hwH264EncoderMaxLongEdge = 960, hwH264EncoderMaxFps = 20)
        val weakCtrl = s23Caps.copy(hwH264DecoderMaxLongEdge = 800)

        val resolved = PresetSelector.resolve(StreamPreset.SHARP, weakHost, weakCtrl)
        assertEquals(800, resolved.maxLongEdge)
        assertEquals(20, resolved.fps)
        assertTrue("Bitrate should scale down from 3000", resolved.bitrateKbps < 3000)
        assertTrue("Bitrate must stay >= 800 kbps", resolved.bitrateKbps >= PresetSelector.MIN_BITRATE_KBPS)
    }
}
