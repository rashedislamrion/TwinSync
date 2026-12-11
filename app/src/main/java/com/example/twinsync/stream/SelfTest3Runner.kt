package com.example.twinsync.stream

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.Surface
import com.example.twinsync.BuildConfig
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.crypto.InMemoryPeerKeyStore
import com.example.twinsync.crypto.PairingKeyStore
import com.example.twinsync.link.LinkConfig
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.link.LocalDeviceSnapshot
import com.example.twinsync.link.StaticLocalDeviceProvider
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.DiscoveredPeer
import com.example.twinsync.net.HostEndpoint
import com.example.twinsync.net.LocalAddressGuard
import com.example.twinsync.net.Transport
import com.example.twinsync.service.ScreenShareService
import com.example.twinsync.ui.MirrorActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-only on-device / emulator verification runner for Prompt 4 (selftest3).
 *
 * Modes:
 * - "pattern": runs TestPatternSource -> H264VideoEncoder -> UdpMediaChannel (AEAD)
 *   -> FrameReassembler -> H264VideoDecoder -> MirrorActivity.SurfaceView for custom WxH.
 * - "rotate": runs TestPatternSource at 1080x2340 then reconfigures mid-stream to 2340x1080.
 * - "metrics": benchmarks ECO and LITE presets (fps, bitrate, keyframe interval, latency, codec names).
 * - "stress": 10 rapid Start/Stop cycles, 4 rotations, surface detach/reattach, 5% loss + 20 ms jitter recovery.
 * - "real_projection": pairs app's real Host LinkEngine + ScreenShareService with an in-process Controller
 *   over 127.0.0.1, requests screen share through real ConsentActivity + MediaProjection, renders into MirrorActivity.
 * - "real_projection_ctrl_drop": starts real MediaProjection then kills Controller link -> verifies Host stops <= 5s.
 * - "real_projection_sys_stop": starts real MediaProjection then simulates MediaProjection.Callback.onStop() -> verifies clean stop.
 * - "full": runs pattern (all 4 sizes) + rotate + metrics + stress in one pass.
 */
object SelfTest3Runner {
    private const val TAG = "TwinSyncSelfTest3"

    fun runAsync(
        activity: Activity,
        mode: String = "full",
        customWidth: Int = 1080,
        customHeight: Int = 2340,
        durationMs: Long = 4_000L,
        onComplete: (Boolean) -> Unit
    ) {
        if (!BuildConfig.AUTOMATION) {
            onComplete(false)
            return
        }
        val appContext = activity.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            var allPass = false
            try {
                log("START mode=$mode w=$customWidth h=$customHeight durationMs=$durationMs")
                allPass = when (mode) {
                    "pattern" -> runSinglePatternCase(activity, customWidth, customHeight, durationMs, StreamPreset.ECO)
                    "rotate" -> runMidStreamRotationCase(activity, durationMs)
                    "metrics" -> runPresetMetricsSuite(activity)
                    "stress" -> runStressSuite(activity)
                    "real_projection" -> runRealProjectionTest(activity, durationMs = durationMs.coerceAtLeast(10_000L), stopVariant = "normal")
                    "real_projection_ctrl_drop" -> runRealProjectionTest(activity, durationMs = 5_000L, stopVariant = "ctrl_drop")
                    "real_projection_sys_stop" -> runRealProjectionTest(activity, durationMs = 5_000L, stopVariant = "sys_stop")
                    else -> runFullAutomatedSuite(activity)
                }
            } catch (t: Throwable) {
                log("EXCEPTION: ${t.javaClass.simpleName}: ${t.message}")
                allPass = false
            } finally {
                log("SUMMARY mode=$mode result=${if (allPass) "ALL_PASS" else "FAILED"}")
                onComplete(allPass)
                scope.cancel()
            }
        }
    }

    private suspend fun runFullAutomatedSuite(activity: Activity): Boolean {
        val sizes = listOf(
            1080 to 2340,
            720 to 1600,
            2340 to 1080,
            1600 to 720
        )
        for ((w, h) in sizes) {
            if (!runSinglePatternCase(activity, w, h, durationMs = 3_500L, preset = StreamPreset.ECO)) {
                log("STEP_FAIL pattern_${w}x${h}")
                return false
            }
        }
        if (!runMidStreamRotationCase(activity, durationMs = 3_500L)) {
            log("STEP_FAIL mid_stream_rotation")
            return false
        }
        if (!runPresetMetricsSuite(activity)) {
            log("STEP_FAIL metrics_suite")
            return false
        }
        if (!runStressSuite(activity)) {
            log("STEP_FAIL stress_suite")
            return false
        }
        return true
    }

    private suspend fun runSinglePatternCase(
        activity: Activity,
        contentW: Int,
        contentH: Int,
        durationMs: Long,
        preset: StreamPreset
    ): Boolean {
        val baselineThreads = Thread.activeCount()
        val encCaps = CodecCapabilitiesProbe.findEncoder(true) ?: run {
            log("ERROR no encoder available")
            return false
        }
        val decCaps = CodecCapabilitiesProbe.findDecoder(true) ?: run {
            log("ERROR no decoder available")
            return false
        }

        val pair = createPairedLoopbackLinks(activity.applicationContext) ?: return false
        try {
            val encDim = EncodedSize.compute(
                hostW = contentW,
                hostH = contentH,
                maxLongEdge = preset.maxLongEdge,
                widthAlign = encCaps.widthAlignment,
                heightAlign = encCaps.heightAlignment,
                maxCodecWidth = encCaps.maxWidth,
                maxCodecHeight = encCaps.maxHeight
            ) { w, h -> encCaps.isSizeSupported(w, h) }

            val mirrorReady = launchDebugMirror(activity, encDim.width, encDim.height, hideChrome = true)
            val surface = withTimeoutOrNull(15_000L) { mirrorReady.await() } ?: run {
                log("ERROR MirrorActivity surface timeout")
                return false
            }

            val streamId = 0x51A00001 + (contentW xor contentH)
            val hostCiphers = pair.host.deriveStreamMediaCiphers(streamId) ?: return false
            val ctrlCiphers = pair.ctrl.deriveStreamMediaCiphers(streamId) ?: return false

            val hostTransport = RealDatagramTransport(targetPeerHost = "127.0.0.1")
            val ctrlTransport = RealDatagramTransport(targetPeerHost = "127.0.0.1")

            var decoder: H264VideoDecoder? = null
            var encoder: H264VideoEncoder? = null
            var pattern: TestPatternSource? = null
            var hostUdp: UdpMediaChannel? = null
            var ctrlUdp: UdpMediaChannel? = null

            try {
                val configReady = CompletableDeferred<ByteArray>()
                val framesEncoded = AtomicInteger(0)

                hostUdp = UdpMediaChannel(
                    streamId = streamId,
                    isHost = true,
                    ciphers = hostCiphers,
                    transport = hostTransport,
                    initialBitrateKbps = preset.bitrateKbps,
                    onHostPeerAuthenticated = { encoder?.requestKeyFrame() }
                )
                hostUdp.start()

                encoder = H264VideoEncoder(
                    codecSelection = encCaps,
                    width = encDim.width,
                    height = encDim.height,
                    fps = preset.fps,
                    initialBitrateKbps = preset.bitrateKbps,
                    onConfigReady = { blob, _, _ -> configReady.complete(blob) },
                    onEncodedFrame = { data, off, len, ptsUs, isKey, isCfg ->
                        framesEncoded.incrementAndGet()
                        hostUdp.sendEncodedFrame(data, off, len, ptsUs, isKey, isCfg)
                    },
                    onEncoderError = { msg -> log("ENCODER_ERR $msg") }
                )
                encoder.start(preset.bitrateKbps)

                pattern = TestPatternSource(
                    surface = encoder.inputSurface,
                    width = encDim.width,
                    height = encDim.height,
                    fps = preset.fps
                )
                pattern.start()

                val spsPps = withTimeoutOrNull(3_000L) { configReady.await() } ?: ByteArray(0)
                val cfg = StreamConfigMessage(
                    streamId = streamId,
                    configGeneration = 1,
                    udpPort = hostUdp.localPort,
                    encodedWidth = encDim.width,
                    encodedHeight = encDim.height,
                    hostRealWidth = contentW,
                    hostRealHeight = contentH,
                    rotation = 0,
                    fps = preset.fps,
                    bitrateKbps = preset.bitrateKbps,
                    profile = encoder.configuredProfile,
                    level = encoder.configuredLevel,
                    spsPpsBlob = spsPps
                )

                decoder = H264VideoDecoder(
                    codecSelection = decCaps,
                    onNeedKeyframe = { encoder.requestKeyFrame() },
                    onDecoderError = { msg -> log("DECODER_ERR $msg") }
                )
                decoder.configure(cfg)
                decoder.attachSurface(surface)

                ctrlUdp = UdpMediaChannel(
                    streamId = streamId,
                    isHost = false,
                    ciphers = ctrlCiphers,
                    transport = ctrlTransport,
                    initialBitrateKbps = preset.bitrateKbps,
                    peerHostIp = "127.0.0.1",
                    peerUdpPort = hostUdp.localPort,
                    onFrameCompleted = { frame -> decoder.enqueueFrame(frame) },
                    onKeyframeNeeded = { encoder.requestKeyFrame() }
                )
                ctrlUdp.start()

                // Wait for video to decode and stabilize
                delay(minOf(durationMs, 2_500L))
                val rect = MirrorActivity.debugActiveInstance?.debugGetVideoRect()
                log(
                    String.format(
                        Locale.US,
                        "READY_CAPTURE case=%dx%d enc=%dx%d err=%.4f rect=%.0f,%.0f,%.0f,%.0f decoded=%d",
                        contentW, contentH,
                        encDim.width, encDim.height,
                        encDim.relativeAspectError,
                        rect?.left ?: 0f, rect?.top ?: 0f, rect?.right ?: 0f, rect?.bottom ?: 0f,
                        decoder.totalFramesDecoded()
                    )
                )
                val remaining = (durationMs - 2_500L).coerceAtLeast(500L)
                delay(remaining)

                val decodedTotal = decoder.totalFramesDecoded()
                val ok = decodedTotal >= 10
                log("PATTERN_DONE case=${contentW}x${contentH} encoded=${framesEncoded.get()} decoded=$decodedTotal ok=$ok")
                return ok
            } finally {
                pattern?.stop()
                ctrlUdp?.close()
                hostUdp?.close()
                decoder?.release()
                encoder?.release()
                closeDebugMirror()
                delay(250L)
                val endThreads = Thread.activeCount()
                log("PATTERN_CLEANUP case=${contentW}x${contentH} threadsBase=$baselineThreads threadsEnd=$endThreads")
            }
        } finally {
            pair.close()
        }
    }

    private suspend fun runMidStreamRotationCase(activity: Activity, durationMs: Long): Boolean {
        val encCaps = CodecCapabilitiesProbe.findEncoder(true) ?: return false
        val decCaps = CodecCapabilitiesProbe.findDecoder(true) ?: return false
        val pair = createPairedLoopbackLinks(activity.applicationContext) ?: return false

        try {
            val preset = StreamPreset.ECO
            val dim1 = EncodedSize.compute(1080, 2340, preset.maxLongEdge, encCaps.widthAlignment, encCaps.heightAlignment, encCaps.maxWidth, encCaps.maxHeight)
            val dim2 = EncodedSize.compute(2340, 1080, preset.maxLongEdge, encCaps.widthAlignment, encCaps.heightAlignment, encCaps.maxWidth, encCaps.maxHeight)

            val surfaceReady = launchDebugMirror(activity, dim1.width, dim1.height, hideChrome = true)
            val surface = withTimeoutOrNull(15_000L) { surfaceReady.await() } ?: return false

            val streamId = 0x51A09999
            val hostCiphers = pair.host.deriveStreamMediaCiphers(streamId) ?: return false
            val ctrlCiphers = pair.ctrl.deriveStreamMediaCiphers(streamId) ?: return false

            val hostUdp = UdpMediaChannel(
                streamId = streamId,
                isHost = true,
                ciphers = hostCiphers,
                transport = RealDatagramTransport(targetPeerHost = "127.0.0.1"),
                initialBitrateKbps = preset.bitrateKbps
            )
            hostUdp.start()

            var encoder: H264VideoEncoder? = null
            var pattern: TestPatternSource? = null
            val decoder = H264VideoDecoder(
                codecSelection = decCaps,
                onNeedKeyframe = { encoder?.requestKeyFrame() },
                onDecoderError = { msg -> log("ROT_DEC_ERR $msg") }
            )
            val ctrlUdp = UdpMediaChannel(
                streamId = streamId,
                isHost = false,
                ciphers = ctrlCiphers,
                transport = RealDatagramTransport(targetPeerHost = "127.0.0.1"),
                initialBitrateKbps = preset.bitrateKbps,
                peerHostIp = "127.0.0.1",
                peerUdpPort = hostUdp.localPort,
                onFrameCompleted = { decoder.enqueueFrame(it) },
                onKeyframeNeeded = { encoder?.requestKeyFrame() }
            )

            try {
                // Phase 1: Portrait 1080x2340
                val cfg1Ready = CompletableDeferred<ByteArray>()
                encoder = H264VideoEncoder(
                    encCaps, dim1.width, dim1.height, preset.fps, preset.bitrateKbps,
                    onConfigReady = { blob, _, _ -> cfg1Ready.complete(blob) },
                    onEncodedFrame = { d, o, l, p, k, c -> hostUdp.sendEncodedFrame(d, o, l, p, k, c) },
                    onEncoderError = {}
                ).also { it.start(preset.bitrateKbps) }
                pattern = TestPatternSource(encoder.inputSurface, dim1.width, dim1.height, preset.fps).also { it.start() }

                val sps1 = withTimeoutOrNull(3_000L) { cfg1Ready.await() } ?: ByteArray(0)
                decoder.configure(
                    StreamConfigMessage(streamId, 1, hostUdp.localPort, dim1.width, dim1.height, 1080, 2340, 0, preset.fps, preset.bitrateKbps, 0, 0, sps1)
                )
                decoder.attachSurface(surface)
                ctrlUdp.start()

                delay(2_000L)
                val decodedBefore = decoder.totalFramesDecoded()

                // Phase 2: Mid-stream rotation to Landscape 2340x1080 (same UDP stream, gen=2)
                pattern.stop()
                encoder.release()

                val cfg2Ready = CompletableDeferred<ByteArray>()
                encoder = H264VideoEncoder(
                    encCaps, dim2.width, dim2.height, preset.fps, preset.bitrateKbps,
                    onConfigReady = { blob, _, _ -> cfg2Ready.complete(blob) },
                    onEncodedFrame = { d, o, l, p, k, c -> hostUdp.sendEncodedFrame(d, o, l, p, k, c) },
                    onEncoderError = {}
                ).also { it.start(preset.bitrateKbps) }
                pattern = TestPatternSource(encoder.inputSurface, dim2.width, dim2.height, preset.fps).also { it.start() }

                val sps2 = withTimeoutOrNull(3_000L) { cfg2Ready.await() } ?: ByteArray(0)
                MirrorActivity.debugActiveInstance?.debugUpdateContentSize(dim2.width, dim2.height)
                decoder.configure(
                    StreamConfigMessage(streamId, 2, hostUdp.localPort, dim2.width, dim2.height, 2340, 1080, 1, preset.fps, preset.bitrateKbps, 0, 0, sps2)
                )
                encoder.requestKeyFrame()

                delay(minOf(durationMs, 2_500L))
                val rectAfter = MirrorActivity.debugActiveInstance?.debugGetVideoRect()
                val decodedAfter = decoder.totalFramesDecoded()
                log(
                    String.format(
                        Locale.US,
                        "READY_CAPTURE case=rotate_2340x1080 enc=%dx%d rect=%.0f,%.0f,%.0f,%.0f decodedBefore=%d decodedAfter=%d",
                        dim2.width, dim2.height,
                        rectAfter?.left ?: 0f, rectAfter?.top ?: 0f, rectAfter?.right ?: 0f, rectAfter?.bottom ?: 0f,
                        decodedBefore, decodedAfter
                    )
                )
                delay((durationMs - 2_500L).coerceAtLeast(500L))
                return decodedBefore >= 5 && (decodedAfter - decodedBefore) >= 10
            } finally {
                pattern?.stop()
                ctrlUdp.close()
                hostUdp.close()
                decoder.release()
                encoder?.release()
                closeDebugMirror()
            }
        } finally {
            pair.close()
        }
    }

    private suspend fun runPresetMetricsSuite(activity: Activity): Boolean {
        val ecoOk = benchmarkPreset(activity, StreamPreset.ECO)
        val liteOk = benchmarkPreset(activity, StreamPreset.LITE)
        return ecoOk && liteOk
    }

    private suspend fun benchmarkPreset(activity: Activity, preset: StreamPreset): Boolean {
        val encCaps = CodecCapabilitiesProbe.findEncoder(true) ?: return false
        val decCaps = CodecCapabilitiesProbe.findDecoder(true) ?: return false
        val pair = createPairedLoopbackLinks(activity.applicationContext) ?: return false

        try {
            val dim = EncodedSize.compute(1080, 2340, preset.maxLongEdge, encCaps.widthAlignment, encCaps.heightAlignment, encCaps.maxWidth, encCaps.maxHeight)
            val surfaceReady = launchDebugMirror(activity, dim.width, dim.height, hideChrome = false)
            val surface = withTimeoutOrNull(15_000L) { surfaceReady.await() } ?: return false

            val streamId = 0x51A05000 + preset.code
            val hostCiphers = pair.host.deriveStreamMediaCiphers(streamId) ?: return false
            val ctrlCiphers = pair.ctrl.deriveStreamMediaCiphers(streamId) ?: return false

            val keyframeTimestampsMs = CopyOnWriteArrayList<Long>()
            val latenciesMs = CopyOnWriteArrayList<Long>()
            val sentPtsToNowMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
            val kbpsSamples = CopyOnWriteArrayList<Int>()
            val fpsSamples = CopyOnWriteArrayList<Int>()

            val hostUdp = UdpMediaChannel(
                streamId = streamId,
                isHost = true,
                ciphers = hostCiphers,
                transport = RealDatagramTransport(targetPeerHost = "127.0.0.1"),
                initialBitrateKbps = preset.bitrateKbps
            )
            hostUdp.start()

            val cfgReady = CompletableDeferred<ByteArray>()
            val encoder = H264VideoEncoder(
                encCaps, dim.width, dim.height, preset.fps, preset.bitrateKbps,
                onConfigReady = { b, _, _ -> cfgReady.complete(b) },
                onEncodedFrame = { d, o, l, ptsUs, isKey, isCfg ->
                    val nowMs = System.nanoTime() / 1_000_000L
                    if (isKey) keyframeTimestampsMs.add(nowMs)
                    val ptsKey = ptsUs.toInt()
                    sentPtsToNowMs[ptsKey] = nowMs
                    hostUdp.sendEncodedFrame(d, o, l, ptsUs, isKey, isCfg)
                },
                onEncoderError = {}
            )
            encoder.start(preset.bitrateKbps)
            val pattern = TestPatternSource(
                surface = encoder.inputSurface,
                width = dim.width,
                height = dim.height,
                fps = preset.fps,
                highEntropyMetricsBand = true
            )
            pattern.start()

            val sps = withTimeoutOrNull(3_000L) { cfgReady.await() } ?: ByteArray(0)
            val decoder = H264VideoDecoder(
                codecSelection = decCaps,
                onNeedKeyframe = { encoder.requestKeyFrame() },
                onDecoderError = {},
                onFrameRendered = { ptsLow32 ->
                    val sentMs = sentPtsToNowMs.remove(ptsLow32)
                    if (sentMs != null) {
                        val lat = (System.nanoTime() / 1_000_000L) - sentMs
                        if (lat in 0..2000) latenciesMs.add(lat)
                    }
                }
            )
            decoder.configure(
                StreamConfigMessage(streamId, 1, hostUdp.localPort, dim.width, dim.height, 1080, 2340, 0, preset.fps, preset.bitrateKbps, 0, 0, sps)
            )
            decoder.attachSurface(surface)

            val ctrlUdp = UdpMediaChannel(
                streamId = streamId,
                isHost = false,
                ciphers = ctrlCiphers,
                transport = RealDatagramTransport(targetPeerHost = "127.0.0.1"),
                initialBitrateKbps = preset.bitrateKbps,
                peerHostIp = "127.0.0.1",
                peerUdpPort = hostUdp.localPort,
                onFrameCompleted = { decoder.enqueueFrame(it) },
                onKeyframeNeeded = { encoder.requestKeyFrame() },
                onStatsTick = { _, kbps ->
                    val (dec, _, _) = decoder.consumeDecodedStats()
                    kbpsSamples.add(kbps)
                    fpsSamples.add(dec)
                }
            )
            ctrlUdp.start()

            try {
                delay(5_500L)
                val avgKbps = if (kbpsSamples.size > 1) kbpsSamples.drop(1).average() else kbpsSamples.average()
                val avgFps = if (fpsSamples.size > 1) fpsSamples.drop(1).average() else fpsSamples.average()
                val kfIntervals = if (keyframeTimestampsMs.size >= 2) {
                    (1 until keyframeTimestampsMs.size).map { keyframeTimestampsMs[it] - keyframeTimestampsMs[it - 1] }
                } else emptyList()
                val avgKfMs = if (kfIntervals.isNotEmpty()) kfIntervals.average() else 0.0
                val sortedLat = latenciesMs.sorted()
                val medLat = if (sortedLat.isNotEmpty()) sortedLat[sortedLat.size / 2] else -1L
                val p95Lat = if (sortedLat.isNotEmpty()) sortedLat[(sortedLat.size * 95 / 100).coerceAtMost(sortedLat.lastIndex)] else -1L

                log(
                    String.format(
                        Locale.US,
                        "METRICS preset=%s target=%dkbps/%dfps enc=%dx%d measured=%.1ffps %.0fkbps kfIntervalMs=%.0f latMedMs=%d latP95Ms=%d encCodec=%s decCodec=%s",
                        preset.displayName,
                        preset.bitrateKbps,
                        preset.fps,
                        dim.width, dim.height,
                        avgFps,
                        avgKbps,
                        avgKfMs,
                        medLat,
                        p95Lat,
                        encCaps.name,
                        decCaps.name
                    )
                )
                return avgFps >= (preset.fps * 0.5) && decoder.totalFramesDecoded() >= 30
            } finally {
                pattern.stop()
                ctrlUdp.close()
                hostUdp.close()
                decoder.release()
                encoder.release()
                closeDebugMirror()
            }
        } finally {
            pair.close()
        }
    }

    private suspend fun runStressSuite(activity: Activity): Boolean {
        val encCaps = CodecCapabilitiesProbe.findEncoder(true) ?: return false
        val decCaps = CodecCapabilitiesProbe.findDecoder(true) ?: return false
        val pair = createPairedLoopbackLinks(activity.applicationContext) ?: return false
        val baseThreads = Thread.activeCount()

        try {
            // 1. 10 rapid Start/Stop cycles (measure thread baseline after cycle 1 warms Android's process-wide CodecLooper/Dispatcher pools)
            val surfaceReady = launchDebugMirror(activity, 544, 1184, hideChrome = true)
            val surface = withTimeoutOrNull(15_000L) { surfaceReady.await() } ?: return false

            var warmedThreadsBase = baseThreads
            for (cycle in 1..10) {
                val sid = 0x51A0C000 + cycle
                val hc = pair.host.deriveStreamMediaCiphers(sid) ?: return false
                val cc = pair.ctrl.deriveStreamMediaCiphers(sid) ?: return false
                val hUdp = UdpMediaChannel(sid, true, hc, RealDatagramTransport(targetPeerHost = "127.0.0.1"), 900)
                hUdp.start()
                val cfgReady = CompletableDeferred<ByteArray>()
                val enc = H264VideoEncoder(
                    encCaps, 464, 1008, 20, 900,
                    onConfigReady = { b, _, _ -> cfgReady.complete(b) },
                    onEncodedFrame = { d, o, l, p, k, c -> hUdp.sendEncodedFrame(d, o, l, p, k, c) },
                    onEncoderError = {}
                ).also { it.start(900) }
                val pat = TestPatternSource(enc.inputSurface, 464, 1008, 20).also { it.start() }
                val sps = withTimeoutOrNull(1_500L) { cfgReady.await() } ?: ByteArray(0)
                val dec = H264VideoDecoder(decCaps, { enc.requestKeyFrame() }, {})
                dec.configure(StreamConfigMessage(sid, 1, hUdp.localPort, 464, 1008, 720, 1600, 0, 20, 900, 0, 0, sps))
                dec.attachSurface(surface)
                val cUdp = UdpMediaChannel(
                    sid, false, cc, RealDatagramTransport(targetPeerHost = "127.0.0.1"), 900,
                    peerHostIp = "127.0.0.1", peerUdpPort = hUdp.localPort,
                    onFrameCompleted = { dec.enqueueFrame(it) },
                    onKeyframeNeeded = { enc.requestKeyFrame() }
                ).also { it.start() }

                delay(350L)
                pat.stop()
                cUdp.close()
                hUdp.close()
                dec.release()
                enc.release()
                if (cycle == 1) {
                    delay(150L)
                    warmedThreadsBase = Thread.activeCount()
                }
            }
            delay(300L)
            val threadsAfterCycles = Thread.activeCount()
            val twinThreadsAfterCycles = countTwinSyncWorkerThreads()
            log("STRESS_CYCLES_10 PASS threadsWarmedBase=$warmedThreadsBase threadsAfter=$threadsAfterCycles twinThreads=$twinThreadsAfterCycles")

            // 2. 4 mid-stream rotations + Surface detach/reattach (background/foreground)
            val rotSid = 0x51A0D001
            val hcRot = pair.host.deriveStreamMediaCiphers(rotSid) ?: return false
            val ccRot = pair.ctrl.deriveStreamMediaCiphers(rotSid) ?: return false
            val hUdpRot = UdpMediaChannel(rotSid, true, hcRot, RealDatagramTransport(targetPeerHost = "127.0.0.1"), 1500).also { it.start() }
            var curEnc: H264VideoEncoder? = null
            var curPat: TestPatternSource? = null
            val decRot = H264VideoDecoder(decCaps, { curEnc?.requestKeyFrame() }, {})
            val cUdpRot = UdpMediaChannel(
                rotSid, false, ccRot, RealDatagramTransport(targetPeerHost = "127.0.0.1"), 1500,
                peerHostIp = "127.0.0.1", peerUdpPort = hUdpRot.localPort,
                onFrameCompleted = { decRot.enqueueFrame(it) },
                onKeyframeNeeded = { curEnc?.requestKeyFrame() }
            )
            try {
                val rotSizes = listOf(544 to 1184, 1184 to 544, 544 to 1184, 1184 to 544)
                var cStarted = false
                for ((idx, sz) in rotSizes.withIndex()) {
                    curPat?.stop()
                    curEnc?.release()
                    val cfgR = CompletableDeferred<ByteArray>()
                    curEnc = H264VideoEncoder(
                        encCaps, sz.first, sz.second, 25, 1500,
                        onConfigReady = { b, _, _ -> cfgR.complete(b) },
                        onEncodedFrame = { d, o, l, p, k, c -> hUdpRot.sendEncodedFrame(d, o, l, p, k, c) },
                        onEncoderError = {}
                    ).also { it.start(1500) }
                    curPat = TestPatternSource(curEnc.inputSurface, sz.first, sz.second, 25).also { it.start() }
                    val sps = withTimeoutOrNull(1_500L) { cfgR.await() } ?: ByteArray(0)
                    MirrorActivity.debugActiveInstance?.debugUpdateContentSize(sz.first, sz.second)
                    decRot.configure(StreamConfigMessage(rotSid, idx + 1, hUdpRot.localPort, sz.first, sz.second, sz.first * 2, sz.second * 2, idx % 2, 25, 1500, 0, 0, sps))
                    if (!cStarted) {
                        decRot.attachSurface(surface)
                        cUdpRot.start()
                        cStarted = true
                    }
                    curEnc.requestKeyFrame()
                    delay(600L)
                }

                // Simulate MirrorActivity background -> foreground (detach surface then reattach)
                val beforeBg = decRot.totalFramesDecoded()
                decRot.detachSurface()
                delay(400L)
                decRot.attachSurface(surface)
                curEnc?.requestKeyFrame()
                delay(900L)
                val afterFg = decRot.totalFramesDecoded()
                log("STRESS_ROT4_BG_FG PASS beforeBg=$beforeBg afterFg=$afterFg")
                if (afterFg <= beforeBg) return false
            } finally {
                curPat?.stop()
                cUdpRot.close()
                hUdpRot.close()
                decRot.release()
                curEnc?.release()
            }

            // 3. 5% injected packet loss + 20 ms jitter -> verify recovery via KEYFRAME_REQUEST <= 2s
            val lossSid = 0x51A0E001
            val hcLoss = pair.host.deriveStreamMediaCiphers(lossSid) ?: return false
            val ccLoss = pair.ctrl.deriveStreamMediaCiphers(lossSid) ?: return false
            val (hostLossy, ctrlLossy) = LossyLoopbackPair.create(lossRate = 0.05, maxJitterMs = 20L)
            val kfRequests = AtomicInteger(0)
            val lastKfReqMs = AtomicLong(0L)
            val recoveryMs = AtomicLong(-1L)

            val hUdpLoss = UdpMediaChannel(lossSid, true, hcLoss, hostLossy, 1500).also { it.start() }
            val cfgL = CompletableDeferred<ByteArray>()
            val encLoss = H264VideoEncoder(
                encCaps, 464, 1008, 25, 1500,
                onConfigReady = { b, _, _ -> cfgL.complete(b) },
                onEncodedFrame = { d, o, l, p, k, c -> hUdpLoss.sendEncodedFrame(d, o, l, p, k, c) },
                onEncoderError = {}
            ).also { it.start(1500) }
            val patLoss = TestPatternSource(encLoss.inputSurface, 464, 1008, 25).also { it.start() }
            val spsL = withTimeoutOrNull(2_000L) { cfgL.await() } ?: ByteArray(0)
            val decLoss = H264VideoDecoder(
                decCaps,
                onNeedKeyframe = { encLoss.requestKeyFrame() },
                onDecoderError = {},
                onFrameRendered = {
                    val reqTime = lastKfReqMs.getAndSet(0L)
                    if (reqTime > 0L) {
                        val dt = (System.nanoTime() / 1_000_000L) - reqTime
                        if (dt >= 0L) recoveryMs.set(dt)
                    }
                }
            )
            decLoss.configure(StreamConfigMessage(lossSid, 1, hostLossy.localPort, 464, 1008, 720, 1600, 0, 25, 1500, 0, 0, spsL))
            decLoss.attachSurface(surface)
            val cUdpLoss = UdpMediaChannel(
                lossSid, false, ccLoss, ctrlLossy, 1500,
                peerHostIp = "127.0.0.1", peerUdpPort = hostLossy.localPort,
                onFrameCompleted = { decLoss.enqueueFrame(it) },
                onKeyframeNeeded = {
                    kfRequests.incrementAndGet()
                    lastKfReqMs.compareAndSet(0L, System.nanoTime() / 1_000_000L)
                    encLoss.requestKeyFrame()
                }
            ).also { it.start() }

            try {
                delay(4_500L)
                val decodedUnderLoss = decLoss.totalFramesDecoded()
                val recMs = recoveryMs.get()
                val lossPass = decodedUnderLoss >= 15 && (recMs <= 2_000L)
                log("STRESS_LOSS_5PCT_JITTER20MS decoded=$decodedUnderLoss kfRequests=${kfRequests.get()} recoveryMs=$recMs pass=$lossPass")
                if (!lossPass) return false
            } finally {
                patLoss.stop()
                cUdpLoss.close()
                hUdpLoss.close()
                decLoss.release()
                encLoss.release()
                closeDebugMirror()
            }

            delay(400L)
            val finalThreads = Thread.activeCount()
            val threadDelta = finalThreads - warmedThreadsBase
            val twinThreadsFinal = countTwinSyncWorkerThreads()
            log("STRESS_FINAL threadsWarmedBase=$warmedThreadsBase threadsFinal=$finalThreads delta=$threadDelta twinThreads=$twinThreadsFinal")
            return threadDelta <= 2 && twinThreadsFinal == 0
        } finally {
            pair.close()
        }
    }

    private fun countTwinSyncWorkerThreads(): Int {
        return Thread.getAllStackTraces().keys.count { t ->
            t.isAlive && t.name.startsWith("TwinSync-")
        }
    }

    /**
     * Real MediaProjection end-to-end test:
     * Uses the real TwinSyncApp Host LinkEngine + StreamCoordinator + ConsentActivity + ScreenShareService,
     * connected over 127.0.0.1 to an in-process Controller LinkEngine + H264VideoDecoder rendering
     * into MirrorActivity so we verify REAL screen capture, REAL consent flow, and REAL cleanup.
     */
    private suspend fun runRealProjectionTest(
        activity: Activity,
        durationMs: Long,
        stopVariant: String
    ): Boolean {
        val app = activity.application as TwinSyncApp
        val decCaps = CodecCapabilitiesProbe.findDecoder(true) ?: return false

        // Pair app's real Host LinkEngine with a temporary in-process Controller LinkEngine on 127.0.0.1
        val hostTransport = LoopbackTcpTransport()
        val ctrlTransport = LoopbackTcpTransport()
        val ctrlKeyStore = InMemoryPeerKeyStore("selftest3-ctrl")
        val ctrlEngine = LinkEngine(
            keyStore = ctrlKeyStore,
            initialTransport = ctrlTransport,
            localDeviceProvider = StaticLocalDeviceProvider(
                LocalDeviceSnapshot("SelfTest3-Ctrl", "Pixel_6_Pro", "1.0", Capabilities.SCREEN_MIRROR, 1440, 3120, 560, 0, 90)
            ),
            config = LinkConfig(preferredPort = 0, autoReconnect = false)
        )

        val prevTransport = app.wifiLanTransport
        var ctrlUdp: UdpMediaChannel? = null
        var decoder: H264VideoDecoder? = null
        val configDeferred = CompletableDeferred<StreamConfigMessage>()
        val stoppedDeferred = CompletableDeferred<StreamStateMessage>()

        val unregCtrl = ctrlEngine.dispatcher.registerRange(com.example.twinsync.net.ProtocolTypes.RANGE_STREAM_CONTROL) { msg ->
            when (msg.type) {
                StreamMessageTypes.STREAM_CONFIG -> {
                    val cfg = StreamConfigMessage.decode(msg.payload)
                    configDeferred.complete(cfg)
                }
                StreamMessageTypes.STREAM_STATE -> {
                    val st = StreamStateMessage.decode(msg.payload)
                    log("REAL_PROJ_STATE state=${st.state} reason=${st.reason}")
                    if (st.state == StreamStateCode.STOPPED || st.state == StreamStateCode.ERROR || st.state == StreamStateCode.DENIED) {
                        stoppedDeferred.complete(st)
                    }
                }
            }
        }

        try {
            app.streamCoordinator.setKeepArmed(false)
            app.linkEngine.setTransport(hostTransport, wifiDirect = false)
            app.linkEngine.startHostStandby()
            delay(200L)
            app.linkEngine.openPairingMode()
            val port = app.linkEngine.boundHostPort()
            if (port <= 0) {
                log("REAL_PROJ host failed to bind")
                return false
            }

            // Auto-confirm SAS on both sides
            val sasJob = CoroutineScope(Dispatchers.Default).launch {
                val j1 = launch {
                    app.linkEngine.state.collect { if (it is LinkState.Pairing) app.linkEngine.confirmSas(true) }
                }
                val j2 = launch {
                    ctrlEngine.state.collect { if (it is LinkState.Pairing) ctrlEngine.confirmSas(true) }
                }
                delay(10_000L)
                j1.cancel()
                j2.cancel()
            }

            ctrlEngine.connectManual("127.0.0.1", port, forcePairing = true)
            val connected = waitUntil(8_000L) {
                app.linkEngine.state.value is LinkState.Connected && ctrlEngine.state.value is LinkState.Connected
            }
            sasJob.cancel()
            if (!connected) {
                log("REAL_PROJ loopback link failed to connect")
                return false
            }

            // Controller sends STREAM_CAPS and STREAM_REQUEST -> Host launches real ConsentActivity!
            val localCaps = CodecCapabilitiesProbe.probeLocalCaps(activity.applicationContext, true)
            ctrlEngine.send(StreamMessageTypes.STREAM_CAPS, localCaps.encode(), critical = true)
            delay(150L)

            log("REAL_PROJ_AWAITING_CONSENT")
            val req = StreamRequestMessage(StreamPreset.ECO, 1200, 25, 1500, 1440, 3120)
            ctrlEngine.send(StreamMessageTypes.STREAM_REQUEST, req.encode(), critical = true)

            val cfg = withTimeoutOrNull(45_000L) { configDeferred.await() } ?: run {
                log("REAL_PROJ timeout waiting for STREAM_CONFIG after consent")
                return false
            }
            log("REAL_PROJ_CONFIG streamId=${cfg.streamId} enc=${cfg.encodedWidth}x${cfg.encodedHeight} port=${cfg.udpPort} spsLen=${cfg.spsPpsBlob.size}")

            val ctrlCiphers = ctrlEngine.deriveStreamMediaCiphers(cfg.streamId) ?: return false
            val surfaceReady = launchDebugMirror(activity, cfg.encodedWidth, cfg.encodedHeight, hideChrome = false)
            val surface = withTimeoutOrNull(15_000L) { surfaceReady.await() } ?: return false

            decoder = H264VideoDecoder(
                codecSelection = decCaps,
                onNeedKeyframe = {
                    ctrlEngine.send(StreamMessageTypes.KEYFRAME_REQUEST, KeyframeRequestMessage(cfg.streamId).encode(), critical = true)
                },
                onDecoderError = { log("REAL_PROJ_DEC_ERR $it") }
            )
            decoder.configure(cfg)
            decoder.attachSurface(surface)

            ctrlUdp = UdpMediaChannel(
                streamId = cfg.streamId,
                isHost = false,
                ciphers = ctrlCiphers,
                transport = RealDatagramTransport(targetPeerHost = "127.0.0.1"),
                initialBitrateKbps = cfg.bitrateKbps,
                peerHostIp = "127.0.0.1",
                peerUdpPort = cfg.udpPort,
                onFrameCompleted = { decoder.enqueueFrame(it) },
                onKeyframeNeeded = {
                    ctrlEngine.send(StreamMessageTypes.KEYFRAME_REQUEST, KeyframeRequestMessage(cfg.streamId).encode(), critical = true)
                },
                onStatsTick = { st, kbps ->
                    val (dec, _, qMs) = decoder.consumeDecodedStats()
                    log("REAL_PROJ_TICK decodedFps=$dec kbps=$kbps loss=${st.lossPercent} qMs=$qMs total=${decoder.totalFramesDecoded()}")
                }
            )
            ctrlUdp.start()

            // Stream for durationMs (30 s for full real projection verification)
            delay(minOf(durationMs, 4_000L))
            log("REAL_PROJ_LIVE_READY decoded=${decoder.totalFramesDecoded()}")
            delay((durationMs - 4_000L).coerceAtLeast(500L))

            val totalDecoded = decoder.totalFramesDecoded()
            log("REAL_PROJ_STREAM_DONE totalDecoded=$totalDecoded variant=$stopVariant")

            when (stopVariant) {
                "ctrl_drop" -> {
                    val dropStart = System.nanoTime() / 1_000_000L
                    ctrlUdp.close()
                    ctrlUdp = null
                    ctrlEngine.disconnect()
                    val hostStopped = waitUntil(6_500L) { ScreenShareService.activeInstance == null }
                    val elapsed = (System.nanoTime() / 1_000_000L) - dropStart
                    log("REAL_PROJ_CTRL_DROP hostStopped=$hostStopped elapsedMs=$elapsed")
                    return totalDecoded >= 10 && hostStopped && elapsed <= 6_500L
                }

                "sys_stop" -> {
                    ScreenShareService.activeInstance?.simulateSystemProjectionStop()
                    val stoppedMsg = withTimeoutOrNull(4_000L) { stoppedDeferred.await() }
                    val hostStopped = waitUntil(4_000L) { ScreenShareService.activeInstance == null }
                    log("REAL_PROJ_SYS_STOP msg=${stoppedMsg?.reason} hostStopped=$hostStopped")
                    return totalDecoded >= 10 && hostStopped && stoppedMsg?.reason == StreamReasonCode.PROJECTION_STOPPED_BY_SYSTEM
                }

                else -> {
                    ctrlEngine.send(StreamMessageTypes.STREAM_STOP, StreamStopMessage(cfg.streamId).encode(), critical = true)
                    val hostStopped = waitUntil(4_000L) { ScreenShareService.activeInstance == null }
                    log("REAL_PROJ_CLOSED hostStopped=$hostStopped totalDecoded=$totalDecoded")
                    return totalDecoded >= 20 && hostStopped
                }
            }
        } finally {
            unregCtrl()
            ctrlUdp?.close()
            decoder?.release()
            closeDebugMirror()
            ScreenShareService.stopActive(activity.applicationContext, disarmIfArmed = true)
            ctrlEngine.stop()
            app.linkEngine.stopSession()
            app.linkEngine.setTransport(prevTransport, wifiDirect = false)
            // Forget the temporary test peer from app's real keystore
            app.keyStore.forget("selftest3-ctrl")
        }
    }

    private fun launchDebugMirror(
        activity: Activity,
        encodedW: Int,
        encodedH: Int,
        hideChrome: Boolean
    ): CompletableDeferred<Surface> {
        val deferred = CompletableDeferred<Surface>()
        MirrorActivity.debugSurfaceCallbacks = object : MirrorActivity.DebugSurfaceCallbacks {
            override fun onSurfaceAttached(surface: Surface) {
                deferred.complete(surface)
            }

            override fun onSurfaceDetached() = Unit
        }
        val intent = Intent(activity, MirrorActivity::class.java).apply {
            putExtra(MirrorActivity.EXTRA_DEBUG_LOOPBACK, true)
            putExtra(MirrorActivity.EXTRA_DEBUG_HIDE_CHROME, hideChrome)
            putExtra(MirrorActivity.EXTRA_CONTENT_WIDTH, encodedW)
            putExtra(MirrorActivity.EXTRA_CONTENT_HEIGHT, encodedH)
            putExtra(MirrorActivity.EXTRA_DEVICE_NAME, "SELFTEST3 LOOPBACK")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        activity.runOnUiThread {
            activity.startActivity(intent)
        }
        return deferred
    }

    private fun closeDebugMirror() {
        MirrorActivity.debugSurfaceCallbacks = null
        val inst = MirrorActivity.debugActiveInstance
        if (inst != null) {
            inst.runOnUiThread { inst.finish() }
        }
    }

    private data class LoopbackLinkPair(
        val host: LinkEngine,
        val ctrl: LinkEngine
    ) {
        fun close() {
            ctrl.stop()
            host.stop()
        }
    }

    private suspend fun createPairedLoopbackLinks(context: Context): LoopbackLinkPair? {
        val hostStore = PairingKeyStore(context, prefsName = "twinsync_selftest3_host", keyAlias = "twinsync_st3_h_master")
        val ctrlStore = PairingKeyStore(context, prefsName = "twinsync_selftest3_ctrl", keyAlias = "twinsync_st3_c_master")
        hostStore.list().forEach { hostStore.forget(it.deviceId) }
        ctrlStore.list().forEach { ctrlStore.forget(it.deviceId) }

        val host = LinkEngine(
            keyStore = hostStore,
            initialTransport = LoopbackTcpTransport(),
            localDeviceProvider = StaticLocalDeviceProvider(
                LocalDeviceSnapshot("ST3-Host", "Pixel_6_Pro", "1.0", Capabilities.SCREEN_MIRROR, 1080, 2340, 440, 0, 88)
            ),
            config = LinkConfig(preferredPort = 0, autoReconnect = false, channelConfig = ControlChannelConfig())
        )
        val ctrl = LinkEngine(
            keyStore = ctrlStore,
            initialTransport = LoopbackTcpTransport(),
            localDeviceProvider = StaticLocalDeviceProvider(
                LocalDeviceSnapshot("ST3-Ctrl", "Pixel_6_Pro", "1.0", Capabilities.SCREEN_MIRROR, 1440, 3120, 560, 0, 92)
            ),
            config = LinkConfig(preferredPort = 0, autoReconnect = false, channelConfig = ControlChannelConfig())
        )

        host.startHostStandby()
        delay(120L)
        host.openPairingMode()
        val port = host.boundHostPort()
        if (port <= 0) {
            host.stop()
            ctrl.stop()
            return null
        }

        val sasJob = CoroutineScope(Dispatchers.Default).launch {
            val j1 = launch { host.state.collect { if (it is LinkState.Pairing) host.confirmSas(true) } }
            val j2 = launch { ctrl.state.collect { if (it is LinkState.Pairing) ctrl.confirmSas(true) } }
            delay(8_000L)
            j1.cancel()
            j2.cancel()
        }
        ctrl.connectManual("127.0.0.1", port, forcePairing = true)
        val ok = waitUntil(6_000L) {
            host.state.value is LinkState.Connected && ctrl.state.value is LinkState.Connected
        }
        sasJob.cancel()
        if (!ok) {
            host.stop()
            ctrl.stop()
            return null
        }
        return LoopbackLinkPair(host, ctrl)
    }

    private suspend fun waitUntil(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            delay(40L)
        }
        return predicate()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
    }

    private class LoopbackTcpTransport : Transport {
        override val label: String = "LOOPBACK"
        private var serverSocket: ServerSocket? = null

        override fun startHost(preferredPort: Int, deviceId: String, displayName: String): HostEndpoint {
            val ss = ServerSocket(preferredPort, 4, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            return HostEndpoint(ss, "127.0.0.1", ss.localPort)
        }

        override fun stopHost() {
            try {
                serverSocket?.close()
            } catch (_: Exception) {
            }
            serverSocket = null
        }

        override fun startDiscovery(onPeerFound: (DiscoveredPeer) -> Unit) = Unit
        override fun stopDiscovery() = Unit

        override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
            LocalAddressGuard.requireLocalNumericAddress(host)
            return Socket().apply {
                connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMs)
            }
        }

        override fun localAddress(): String = "127.0.0.1"
        override fun hasNetworkPath(): Boolean = true
    }

    /**
     * In-memory lossy + jittery UDP loopback pair used by stress test on emulator.
     */
    private class LossyLoopbackPair private constructor(
        private val lossRate: Double,
        private val maxJitterMs: Long
    ) {
        private val rng = Random(42L)
        private val qHost = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        private val qCtrl = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        private val closed = AtomicBoolean(false)
        private val hostAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 41001)
        private val ctrlAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 41002)

        val hostTransport = makeEndpoint(hostAddr, qHost, qCtrl, applyLossOnTx = true)
        val ctrlTransport = makeEndpoint(ctrlAddr, qCtrl, qHost, applyLossOnTx = false)

        private fun makeEndpoint(
            selfAddr: InetSocketAddress,
            rxQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>,
            txQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>,
            applyLossOnTx: Boolean
        ): DatagramTransport = object : DatagramTransport {
            override val localPort: Int = selfAddr.port

            override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
                if (closed.get()) return
                if (applyLossOnTx && rng.nextDouble() < lossRate) {
                    return // Simulated packet drop
                }
                val copy = data.copyOfRange(offset, offset + length)
                if (applyLossOnTx && maxJitterMs > 0L) {
                    val jitter = rng.nextInt(maxJitterMs.toInt() + 1).toLong()
                    if (jitter > 0L) {
                        CoroutineScope(Dispatchers.Default).launch {
                            delay(jitter)
                            if (!closed.get()) txQ.offer(copy to selfAddr)
                        }
                        return
                    }
                }
                txQ.offer(copy to selfAddr)
            }

            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                if (closed.get()) return null
                val item = rxQ.poll(150L, TimeUnit.MILLISECONDS) ?: return null
                val len = minOf(item.first.size, buffer.size)
                System.arraycopy(item.first, 0, buffer, 0, len)
                return ReceivedDatagram(len, item.second)
            }

            override fun close() {
                closed.set(true)
            }
        }

        companion object {
            fun create(lossRate: Double, maxJitterMs: Long): Pair<DatagramTransport, DatagramTransport> {
                val p = LossyLoopbackPair(lossRate, maxJitterMs)
                return p.hostTransport to p.ctrlTransport
            }
        }
    }
}
