package expo.modules.twabridge

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

class ExpoTwaBridgeModule : Module() {
  private val controller = TwaLaunchController(
    events = object : TwaLaunchController.EventSink {
      override fun send(name: String, body: Map<String, Any?>?) {
        if (body == null) sendEvent(name) else sendEvent(name, body)
      }
    }
  )

  override fun definition() = ModuleDefinition {
    Name("ExpoTwaBridge")

    Events(
      "onMessage",
      "onChannelReady",
      "onChannelError",
      "onChannelClosed",
      "onNavigationEvent",
      "onServiceDisconnected"
    )

    AsyncFunction("launch") {
        url: String,
        displayMode: String,
        fallback: String,
        browserPackage: String?,
        additionalTrustedOrigins: List<String>,
        options: TwaLaunchOptionsRecord?,
        verification: String,
        promise: Promise ->
      launchWhenActivityReady(
        timeoutMs = ACTIVITY_WAIT_TIMEOUT_MS,
        onReady = { activity ->
          controller.launch(
            activity = activity,
            url = url,
            displayMode = displayMode,
            fallback = fallback,
            browserPackage = browserPackage,
            additionalTrustedOrigins = additionalTrustedOrigins,
            options = options,
            verification = verification,
            promise = promise
          )
        },
        onUnavailable = {
          promise.reject(
            "ERR_TWA_NO_ACTIVITY",
            "Cannot launch a Trusted Web Activity without a foreground Activity.",
            null
          )
        }
      )
    }

    AsyncFunction("postMessage") { message: String, promise: Promise ->
      controller.postMessage(message, promise)
    }

    AsyncFunction("isPostMessageReady") {
      controller.isPostMessageReady()
    }

    OnActivityEntersForeground {
      controller.onForeground()
    }

    OnDestroy {
      controller.destroy()
    }
  }

  /**
   * React can mount before a recreated Activity finishes resuming, leaving the
   * previous Activity as the current one while it is being torn down. Wait for
   * the replacement Activity instead of launching against the dying instance.
   */
  private fun launchWhenActivityReady(
    timeoutMs: Long,
    onReady: (Activity) -> Unit,
    onUnavailable: () -> Unit
  ) {
    val current = appContext.currentActivity
    if (isLaunchableActivity(current)) {
      onReady(current!!)
      return
    }

    val deadline = SystemClock.uptimeMillis() + timeoutMs
    val handler = Handler(Looper.getMainLooper())
    handler.post(object : Runnable {
      override fun run() {
        val activity = appContext.currentActivity
        if (isLaunchableActivity(activity)) {
          onReady(activity!!)
          return
        }
        if (SystemClock.uptimeMillis() >= deadline) {
          onUnavailable()
          return
        }
        handler.postDelayed(this, ACTIVITY_WAIT_POLL_MS)
      }
    })
  }

  private fun isLaunchableActivity(activity: Activity?): Boolean =
    activity != null && !activity.isFinishing && !activity.isDestroyed

  private companion object {
    const val ACTIVITY_WAIT_TIMEOUT_MS = 2_000L
    const val ACTIVITY_WAIT_POLL_MS = 16L
  }
}
