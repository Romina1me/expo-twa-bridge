package expo.modules.twabridge

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection

/**
 * Owns one Custom Tabs service binding and its lifecycle callbacks.
 *
 * The binding is kept alive across a transient `onServiceDisconnected` because
 * the system reuses the same [CustomTabsServiceConnection] when the browser
 * process comes back. A binding that died or returned a null binding is dead
 * for good and is released so the owner can decide whether to rebind.
 */
internal class TwaServiceBinding(
  private val appContext: Context,
  private val binder: (
    Context,
    String,
    CustomTabsServiceConnection
  ) -> Boolean = { context, packageName, connection ->
    CustomTabsClient.bindCustomTabsServicePreservePriority(
      context,
      packageName,
      connection
    )
  },
  private val unbinder: (Context, CustomTabsServiceConnection) -> Unit = { context, connection ->
    try {
      context.unbindService(connection)
    } catch (_: IllegalArgumentException) {
      // Already unbound.
    }
  }
) {
  interface Listener {
    fun onConnected(name: ComponentName, client: CustomTabsClient)
    fun onDisconnected(name: ComponentName)
    fun onBindingDied(name: ComponentName)
    fun onNullBinding(name: ComponentName)
    fun onBindRejected()
    fun onBindFailed(error: Throwable)
  }

  var providerPackage: String? = null
    private set

  var client: CustomTabsClient? = null
    private set

  var isBound: Boolean = false
    private set

  var isServiceConnected: Boolean = false
    private set

  /** True between an accepted bind and Android's first connect callback. */
  var isAwaitingConnection: Boolean = false
    private set

  private var connection: CustomTabsServiceConnection? = null
  private var generation = 0

  fun bind(packageName: String, listener: Listener) {
    unbind()
    providerPackage = packageName
    val bindGeneration = generation

    val serviceConnection = object : CustomTabsServiceConnection() {
      private fun isCurrent(): Boolean = bindGeneration == generation

      override fun onCustomTabsServiceConnected(
        name: ComponentName,
        customTabsClient: CustomTabsClient
      ) {
        if (!isCurrent()) return
        client = customTabsClient
        isServiceConnected = true
        isAwaitingConnection = false
        listener.onConnected(name, customTabsClient)
      }

      override fun onServiceDisconnected(name: ComponentName) {
        if (!isCurrent()) return
        client = null
        isServiceConnected = false
        isAwaitingConnection = false
        listener.onDisconnected(name)
      }

      override fun onBindingDied(name: ComponentName) {
        if (!isCurrent()) return
        client = null
        isServiceConnected = false
        isAwaitingConnection = false
        listener.onBindingDied(name)
      }

      override fun onNullBinding(name: ComponentName) {
        if (!isCurrent()) return
        client = null
        isServiceConnected = false
        isAwaitingConnection = false
        listener.onNullBinding(name)
      }
    }

    connection = serviceConnection
    isAwaitingConnection = true
    val accepted = try {
      binder(appContext, packageName, serviceConnection)
    } catch (error: Exception) {
      if (bindGeneration == generation) {
        connection = null
        generation += 1
        isBound = false
        isAwaitingConnection = false
        listener.onBindFailed(error)
      }
      return
    }

    if (bindGeneration != generation) return

    if (!accepted) {
      connection = null
      generation += 1
      isBound = false
      isAwaitingConnection = false
      listener.onBindRejected()
      return
    }

    isBound = true
    Log.i(TAG, "Bound to the $packageName Custom Tabs service (priority preserved).")
  }

  fun unbind() {
    generation += 1
    isBound = false
    isAwaitingConnection = false
    isServiceConnected = false
    client = null
    val currentConnection = connection ?: return
    connection = null
    runCatching { unbinder(appContext, currentConnection) }
      .onFailure { Log.w(TAG, "Could not unbind the Custom Tabs service.", it) }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
