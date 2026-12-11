package com.example.twinsync.stream

import android.media.MediaCodecInfo
import android.view.Surface
import com.example.twinsync.diag.EventLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CodecLadderTest {

    private val fakeHwCodec = CodecSelection(
        name = "c2.qcom.avc.encoder",
        isHardware = true,
        maxWidth = 3840,
        maxHeight = 2160,
        widthAlignment = 16,
        heightAlignment = 16,
        maxFps = 60,
        preferredProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
        preferredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel41,
        videoCapabilities = null
    )

    private val fakeSwCodec = CodecSelection(
        name = "c2.android.avc.encoder",
        isHardware = false,
        maxWidth = 1920,
        maxHeight = 1080,
        widthAlignment = 16,
        heightAlignment = 16,
        maxFps = 30,
        preferredProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
        preferredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel31,
        videoCapabilities = null
    )

    private val testProfile = ResolvedStreamProfile(
        preset = StreamPreset.SHARP,
        maxLongEdge = 1600,
        fps = 30,
        bitrateKbps = 2500,
        sharpAllowed = true
    )

    @Before
    fun setUp() {
        EventLog.clear()
    }

    @Test
    fun testStep1HwMainCbr() {
        val config = CodecLadderPlanner.planEncoderStep(
            step = EncoderStep.STEP_1_HW_MAIN_CBR,
            realWidth = 1080,
            realHeight = 2400,
            profile = testProfile,
            hwCodec = fakeHwCodec,
            swCodec = fakeSwCodec
        )
        assertNotNull(config)
        assertEquals(EncoderStep.STEP_1_HW_MAIN_CBR, config!!.step)
        assertEquals("c2.qcom.avc.encoder", config.codecSelection.name)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, config.profile)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, config.bitrateMode)
        assertTrue(config.useLowLatencyExtras)
        assertEquals(30, config.fps)
        assertEquals(2500, config.bitrateKbps)
        assertFalse(config.isSoftware)
    }

    @Test
    fun testStep2HwBaselineMinimal() {
        val config = CodecLadderPlanner.planEncoderStep(
            step = EncoderStep.STEP_2_HW_BASELINE_MINIMAL,
            realWidth = 1080,
            realHeight = 2400,
            profile = testProfile,
            hwCodec = fakeHwCodec,
            swCodec = fakeSwCodec
        )
        assertNotNull(config)
        assertEquals(EncoderStep.STEP_2_HW_BASELINE_MINIMAL, config!!.step)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, config.profile)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, config.bitrateMode)
        assertFalse(config.useLowLatencyExtras)
        assertFalse(config.isSoftware)
    }

    @Test
    fun testStep3HwVbr() {
        val config = CodecLadderPlanner.planEncoderStep(
            step = EncoderStep.STEP_3_HW_VBR,
            realWidth = 1080,
            realHeight = 2400,
            profile = testProfile,
            hwCodec = fakeHwCodec,
            swCodec = fakeSwCodec
        )
        assertNotNull(config)
        assertEquals(EncoderStep.STEP_3_HW_VBR, config!!.step)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, config.bitrateMode)
        assertFalse(config.useLowLatencyExtras)
    }

    @Test
    fun testStep4Hw75PercentScaled() {
        val config = CodecLadderPlanner.planEncoderStep(
            step = EncoderStep.STEP_4_HW_75_PERCENT,
            realWidth = 1080,
            realHeight = 2400,
            profile = testProfile,
            hwCodec = fakeHwCodec,
            swCodec = fakeSwCodec
        )
        assertNotNull(config)
        assertEquals(EncoderStep.STEP_4_HW_75_PERCENT, config!!.step)
        // 75% of 1600 = 1200 maxLongEdge
        val longEdge = maxOf(config.width, config.height)
        assertTrue("Long edge $longEdge should be <= 1200", longEdge <= 1200)
        assertEquals((2500 * 3) / 4, config.bitrateKbps)
        // Aspect ratio exactness check: original 1080/2400 = 0.45
        val originalRatio = 1080.0 / 2400.0
        val scaledRatio = config.width.toDouble() / config.height.toDouble()
        assertEquals(originalRatio, scaledRatio, 0.05)
    }

    @Test
    fun testStep5SoftwareAvcFallback() {
        val config = CodecLadderPlanner.planEncoderStep(
            step = EncoderStep.STEP_5_SW_AVC,
            realWidth = 1080,
            realHeight = 2400,
            profile = testProfile,
            hwCodec = fakeHwCodec,
            swCodec = fakeSwCodec
        )
        assertNotNull(config)
        assertEquals(EncoderStep.STEP_5_SW_AVC, config!!.step)
        assertEquals("c2.android.avc.encoder", config.codecSelection.name)
        assertTrue(config.isSoftware)
        // Long edge <= 960, fps <= 24, bitrate <= 1500
        val longEdge = maxOf(config.width, config.height)
        assertTrue("SW long edge $longEdge must be <= 960", longEdge <= 960)
        assertTrue("SW FPS ${config.fps} must be <= 24", config.fps <= 24)
        assertTrue("SW bitrate ${config.bitrateKbps} must be <= 1500", config.bitrateKbps <= 1500)
    }

    @Test
    fun testNoHwEncoderSkipsToSoftware() {
        val steps = CodecLadderPlanner.planAllSteps(
            realWidth = 720,
            realHeight = 1600,
            profile = testProfile,
            hwCodec = null,
            swCodec = fakeSwCodec
        )
        // Steps 1-4 require HW codec, so only Step 5 should be produced
        assertEquals(1, steps.size)
        assertEquals(EncoderStep.STEP_5_SW_AVC, steps[0].step)
        assertTrue(steps[0].isSoftware)
    }
}
