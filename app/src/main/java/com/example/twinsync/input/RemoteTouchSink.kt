package com.example.twinsync.input

import android.os.SystemClock
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Controller-side touch sink connecting AspectFitFrame touch input to
 * GestureClassifier and authenticated TCP control channel transmission.
 */
class RemoteTouchSink(
    private val linkEngine: LinkEngine
) : GestureListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var streamId: Int = 0

    @Volatile
    var configGeneration: Int = 0

    @Volatile
    var isViewOnly: Boolean = false

    private val classifier = GestureClassifier(this)
    private var trackingPointer = false

    // Bounded outgoing queue: drops oldest MOVE messages under backpressure; never drops BEGIN/END/CANCEL/TAP
    private data class OutboundMessage(val type: Byte, val payload: ByteArray, val isMove: Boolean)

    private val outboundQueue = MutableSharedFlow<OutboundMessage>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    init {
        scope.launch {
            outboundQueue.collect { msg ->
                val st = linkEngine.state.value
                val sent = if (st is LinkState.Connected) {
                    linkEngine.send(msg.type, msg.payload, critical = !msg.isMove)
                } else {
                    false
                }
                if (com.example.twinsync.BuildConfig.AUTOMATION && !msg.isMove) {
                    android.util.Log.e("TwinSyncTouchSink", "TX type=0x${Integer.toHexString(msg.type.toInt() and 0xFF)} sent=$sent state=${st::class.java.simpleName}")
                }
            }
        }
    }

    /**
     * Feeds a PointerEvent in View pixels through CoordinateMapper and GestureClassifier.
     */
    fun processPointerEvent(event: PointerEvent, videoRect: RectBounds) {
        if (isViewOnly) {
            android.util.Log.i("TwinSyncTouchSink", "processPointerEvent: dropped because isViewOnly=true")
            return
        }

        when (event.action) {
            PointerEvent.ACTION_DOWN -> {
                val mapped = CoordinateMapper.mapToNormalized(event.x, event.y, videoRect)
                if (mapped != null) {
                    trackingPointer = true
                    val uX = CoordinateMapper.normalizedToUint16(mapped.first)
                    val uY = CoordinateMapper.normalizedToUint16(mapped.second)
                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_DOWN,
                        pointerId = event.pointerId,
                        x = uX,
                        y = uY,
                        timeMs = event.timeMs
                    )
                } else {
                    trackingPointer = false
                }
            }

            PointerEvent.ACTION_POINTER_DOWN -> {
                if (trackingPointer) {
                    val p0Clamped = CoordinateMapper.clampToNormalized(event.x, event.y, videoRect)
                    val u0X = CoordinateMapper.normalizedToUint16(p0Clamped.first)
                    val u0Y = CoordinateMapper.normalizedToUint16(p0Clamped.second)

                    val p1 = event.secondPointer
                    val secondPtr = if (p1 != null) {
                        val p1Clamped = CoordinateMapper.clampToNormalized(p1.x, p1.y, videoRect)
                        StrokePointer(
                            CoordinateMapper.normalizedToUint16(p1Clamped.first),
                            CoordinateMapper.normalizedToUint16(p1Clamped.second)
                        )
                    } else null

                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_POINTER_DOWN,
                        pointerId = event.pointerId,
                        x = u0X,
                        y = u0Y,
                        timeMs = event.timeMs,
                        secondPointer = secondPtr
                    )
                }
            }

            PointerEvent.ACTION_MOVE -> {
                if (trackingPointer) {
                    // Drags that leave video rect are clamped to edge
                    val p0Clamped = CoordinateMapper.clampToNormalized(event.x, event.y, videoRect)
                    val u0X = CoordinateMapper.normalizedToUint16(p0Clamped.first)
                    val u0Y = CoordinateMapper.normalizedToUint16(p0Clamped.second)

                    val p1 = event.secondPointer
                    val secondPtr = if (p1 != null) {
                        val p1Clamped = CoordinateMapper.clampToNormalized(p1.x, p1.y, videoRect)
                        StrokePointer(
                            CoordinateMapper.normalizedToUint16(p1Clamped.first),
                            CoordinateMapper.normalizedToUint16(p1Clamped.second)
                        )
                    } else null

                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_MOVE,
                        pointerId = event.pointerId,
                        x = u0X,
                        y = u0Y,
                        timeMs = event.timeMs,
                        secondPointer = secondPtr
                    )
                }
            }

            PointerEvent.ACTION_POINTER_UP -> {
                if (trackingPointer) {
                    val p0Clamped = CoordinateMapper.clampToNormalized(event.x, event.y, videoRect)
                    val u0X = CoordinateMapper.normalizedToUint16(p0Clamped.first)
                    val u0Y = CoordinateMapper.normalizedToUint16(p0Clamped.second)
                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_POINTER_UP,
                        pointerId = event.pointerId,
                        x = u0X,
                        y = u0Y,
                        timeMs = event.timeMs
                    )
                }
            }

            PointerEvent.ACTION_UP -> {
                if (trackingPointer) {
                    val p0Clamped = CoordinateMapper.clampToNormalized(event.x, event.y, videoRect)
                    val u0X = CoordinateMapper.normalizedToUint16(p0Clamped.first)
                    val u0Y = CoordinateMapper.normalizedToUint16(p0Clamped.second)
                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_UP,
                        pointerId = event.pointerId,
                        x = u0X,
                        y = u0Y,
                        timeMs = event.timeMs
                    )
                    trackingPointer = false
                }
            }

            PointerEvent.ACTION_CANCEL -> {
                if (trackingPointer) {
                    classifier.onPointerEvent(
                        action = PointerEvent.ACTION_CANCEL,
                        pointerId = event.pointerId,
                        x = 0,
                        y = 0,
                        timeMs = event.timeMs
                    )
                    trackingPointer = false
                }
            }
        }
    }

    override fun onTap(x: Int, y: Int, pressMs: Int, count: Int) {
        if (com.example.twinsync.BuildConfig.AUTOMATION) {
            android.util.Log.e("TwinSyncTouchSink", "onTap: x=$x, y=$y, streamId=$streamId, gen=$configGeneration, isViewOnly=$isViewOnly")
        }
        if (isViewOnly || streamId == 0) return
        val tap = TapMessage(
            streamId = streamId,
            configGeneration = configGeneration,
            nx = x,
            ny = y,
            pressMs = pressMs,
            count = count
        )
        outboundQueue.tryEmit(OutboundMessage(InputMessageTypes.TAP, tap.encode(), isMove = false))
    }

    override fun onStroke(gestureId: Int, phase: StrokePhase, pointerCount: Int, samples: List<StrokeSample>) {
        android.util.Log.i("TwinSyncTouchSink", "onStroke: gestureId=$gestureId, phase=$phase, streamId=$streamId, isViewOnly=$isViewOnly")
        if (isViewOnly || streamId == 0) return
        val stroke = StrokeMessage(
            streamId = streamId,
            configGeneration = configGeneration,
            gestureId = gestureId,
            phase = phase,
            pointerCount = pointerCount,
            samples = samples
        )
        val isMove = phase == StrokePhase.MOVE
        outboundQueue.tryEmit(OutboundMessage(InputMessageTypes.STROKE, stroke.encode(), isMove = isMove))
    }

    fun sendKey(action: KeyAction) {
        if (com.example.twinsync.BuildConfig.AUTOMATION) {
            android.util.Log.e("TwinSyncTouchSink", "sendKey action=$action isViewOnly=$isViewOnly streamId=$streamId gen=$configGeneration")
        }
        if (isViewOnly) return
        val key = KeyMessage(action)
        outboundQueue.tryEmit(OutboundMessage(InputMessageTypes.KEY, key.encode(), isMove = false))
    }

    fun sendText(mode: TextMode, text: String) {
        if (isViewOnly) return
        val txt = TextMessage(mode, text)
        outboundQueue.tryEmit(OutboundMessage(InputMessageTypes.TEXT, txt.encode(), isMove = false))
    }
}
