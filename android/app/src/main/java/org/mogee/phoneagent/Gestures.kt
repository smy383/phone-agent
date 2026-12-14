package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 탭·밀기·길게 — dispatchGesture 를 동기로 감싼다(명령 스레드에서 호출) */
class Gestures(private val svc: AccessibilityService, private val beforeAfter: (Boolean) -> Unit) {

    private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, start: Long, dur: Long) =
        GestureDescription.StrokeDescription(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, start, dur)

    private fun run(vararg strokes: GestureDescription.StrokeDescription): Boolean {
        val g = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        val latch = CountDownLatch(1)
        var ok = false
        try {
            beforeAfter(true)   // 멈춤 띠가 손가락을 가로채지 않게 잠깐 터치 통과(+직전 재확인, 예외여도 finally 로 복구)
            val sent = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!sent) return false
            latch.await(10, TimeUnit.SECONDS)
        } finally {
            beforeAfter(false)
        }
        return ok
    }

    fun tap(x: Float, y: Float) = run(stroke(x, y, x, y, 0, 60))

    fun doubleTap(x: Float, y: Float) = run(stroke(x, y, x, y, 0, 50), stroke(x, y, x, y, 150, 50))

    fun longPress(x: Float, y: Float, ms: Long) = run(stroke(x, y, x, y, 0, ms))

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 350) = run(stroke(x1, y1, x2, y2, 0, ms))
}
