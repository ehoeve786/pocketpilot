package app.pocketpilot.capability.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Log
import android.view.Display
import app.pocketpilot.capability.api.BackendIds
import app.pocketpilot.capability.api.screen.Frame
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** CAPTURE_SCREEN, third backend in spec section 6: the Accessibility screenshot API (Android 11+). */
class A11yScreenCapturer : ScreenCapturer {
    override val backendId: String = BackendIds.ACCESSIBILITY
    override val available: StateFlow<Boolean> = A11yBridge.connected

    override suspend fun capture(): Frame {
        val service = A11yBridge.require()
        val first = takeScreenshot(service)
        // The system allows roughly three screenshots a second; wait once and retry when asked to.
        val result =
            if (first is Shot.Failed && first.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                delay(RETRY_DELAY_MS)
                takeScreenshot(service)
            } else {
                first
            }
        return when (result) {
            is Shot.Taken -> {
                result.frame
            }

            is Shot.Failed -> {
                if (result.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                    throw ToolException(ToolErrorCode.PROTECTED_SCREEN, "The app on screen blocks screenshots")
                } else {
                    throw ToolException(ToolErrorCode.INTERNAL_ERROR, "The screenshot failed (code ${result.code})", "Retry in a moment")
                }
            }
        }
    }

    private sealed interface Shot {
        class Taken(
            val frame: Frame,
        ) : Shot

        class Failed(
            val code: Int,
        ) : Shot
    }

    private suspend fun takeScreenshot(service: AccessibilityService): Shot =
        suspendCancellableCoroutine { continuation ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        // A failed copy (out of memory for a full-size frame, say) must still end the wait.
                        val frame =
                            runCatching { toFrame(screenshot) }
                                .onFailure { Log.w(TAG, "The screenshot could not be converted", it) }
                                .getOrNull()
                        continuation.resume(frame?.let(Shot::Taken) ?: Shot.Failed(-1))
                    }

                    override fun onFailure(errorCode: Int) = continuation.resume(Shot.Failed(errorCode))
                },
            )
        }

    private fun toFrame(screenshot: AccessibilityService.ScreenshotResult): Frame? =
        screenshot.hardwareBuffer.use {
            val hardware = Bitmap.wrapHardwareBuffer(it, screenshot.colorSpace)
            val software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
            hardware?.recycle()
            software?.let { bitmap ->
                try {
                    // Full resolution: redaction boxes, crop regions and taps are in screen pixels.
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    Frame(bitmap.width, bitmap.height, pixels)
                } finally {
                    bitmap.recycle()
                }
            }
        }

    private companion object {
        const val TAG = "A11yScreenCapturer"
        const val RETRY_DELAY_MS = 400L

        // One shared thread: every capturer, and every screenshot, runs in order instead of each leaving a thread behind.
        val screenshotExecutor: Executor = Executors.newSingleThreadExecutor()
    }
}
