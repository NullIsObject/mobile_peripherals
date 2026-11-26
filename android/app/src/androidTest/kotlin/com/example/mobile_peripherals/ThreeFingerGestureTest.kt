package com.example.mobile_peripherals

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThreeFingerGestureTest {
    @Test
    fun injectThreeFingerUpSwipe() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var x = FloatArray(3)
            var centerY = 0f
            var topY = 0f
            scenario.onActivity { activity ->
                val metrics = activity.resources.displayMetrics
                centerY = metrics.heightPixels * 0.65f
                topY = metrics.heightPixels * 0.35f
                x = floatArrayOf(
                    metrics.widthPixels * 0.35f,
                    metrics.widthPixels * 0.50f,
                    metrics.widthPixels * 0.65f,
                )
            }

            val instrumentation =
                InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            // The app restores its HID session asynchronously.
            SystemClock.sleep(8_000L)
            val downTime = SystemClock.uptimeMillis()

            fun inject(
                action: Int,
                pointerCount: Int,
                actionIndex: Int,
                currentY: Float,
            ) {
                val properties =
                    Array(pointerCount) { pointer ->
                        MotionEvent.PointerProperties().apply {
                            id = pointer
                            toolType = MotionEvent.TOOL_TYPE_FINGER
                        }
                    }
                val coordinates =
                    Array(pointerCount) { pointer ->
                        MotionEvent.PointerCoords().apply {
                            this.x = x[pointer]
                            y = currentY
                            pressure = 1f
                            size = 0.1f
                        }
                    }
                val event =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        action or
                            (actionIndex shl
                                MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        pointerCount,
                        properties,
                        coordinates,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        InputDevice.SOURCE_TOUCHSCREEN,
                        0,
                    )
                try {
                    check(
                        instrumentation.uiAutomation.injectInputEvent(
                            event,
                            true,
                        ),
                    ) {
                        "Failed to inject three-finger MotionEvent."
                    }
                } finally {
                    event.recycle()
                }
            }

            inject(MotionEvent.ACTION_DOWN, 1, 0, centerY)
            inject(MotionEvent.ACTION_POINTER_DOWN, 2, 1, centerY)
            inject(MotionEvent.ACTION_POINTER_DOWN, 3, 2, centerY)
            repeat(12) { step ->
                SystemClock.sleep(16L)
                val y = centerY + (topY - centerY) * (step + 1) / 12f
                inject(MotionEvent.ACTION_MOVE, 3, 0, y)
            }
            inject(MotionEvent.ACTION_POINTER_UP, 3, 2, topY)
            inject(MotionEvent.ACTION_POINTER_UP, 2, 1, topY)
            inject(MotionEvent.ACTION_UP, 1, 0, topY)
            Log.i(TAG, "Injected three-finger up swipe.")
        }
    }

    private companion object {
        const val TAG = "ThreeFingerGestureTest"
    }
}
