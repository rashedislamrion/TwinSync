package com.example.twinsync.input

import org.junit.Assert.assertTrue
import org.junit.Test

class SelfTest4RunnerTest {

    @Test
    fun testAllSelfTest4SuitesPass() {
        assertTrue("testInputProtocol failed", SelfTest4Runner.testInputProtocol())
        assertTrue("testAudioProtocol failed", SelfTest4Runner.testAudioProtocol())
        assertTrue("testCoordinateAccuracy failed", SelfTest4Runner.testCoordinateAccuracy())
        assertTrue("testGestureClassification failed", SelfTest4Runner.testGestureClassification())
        assertTrue("testStrokeChunkPlanner failed", SelfTest4Runner.testStrokeChunkPlanner())
        assertTrue("testOpusCsd failed", SelfTest4Runner.testOpusCsd())
        assertTrue("testAudioDatagramAead failed", SelfTest4Runner.testAudioDatagramAead())
        assertTrue("testAdaptiveJitterBuffer failed", SelfTest4Runner.testAdaptiveJitterBuffer())
        assertTrue("testToneFrequencyCheck failed", SelfTest4Runner.testToneFrequencyCheck())
        assertTrue("testLifecycleLeakAudit failed", SelfTest4Runner.testLifecycleLeakAudit())
    }
}
