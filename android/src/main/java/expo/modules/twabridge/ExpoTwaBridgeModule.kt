package expo.modules.twabridge

import androidx.browser.customtabs.CustomTabsService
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
      val activity = appContext.currentActivity
      if (activity == null) {
        promise.reject(
          "ERR_TWA_NO_ACTIVITY",
          "Cannot launch a Trusted Web Activity without a foreground Activity.",
          null
        )
        return@AsyncFunction
      }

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
    }

    AsyncFunction("postMessage") { message: String, promise: Promise ->
      if (!controller.isActive) {
        promise.reject(
          "ERR_TWA_POSTMESSAGE_NOT_READY",
          "The PostMessage channel is not ready. Launch a TWA with postMessage enabled first.",
          null
        )
        return@AsyncFunction
      }

      when (val result = controller.postMessage(message)) {
        null -> promise.reject(
          "ERR_TWA_POSTMESSAGE_NOT_READY",
          "The PostMessage channel is not ready.",
          null
        )
        CustomTabsService.RESULT_SUCCESS -> promise.resolve(null)
        else -> promise.reject(
          "ERR_TWA_POSTMESSAGE_FAILED",
          "The browser rejected the PostMessage (result code $result).",
          null
        )
      }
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
}
