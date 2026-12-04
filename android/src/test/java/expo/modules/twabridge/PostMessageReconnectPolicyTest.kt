package expo.modules.twabridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostMessageReconnectPolicyTest {

  private fun state(
    autoReconnect: Boolean = true,
    launchSettled: Boolean = true,
    postMessageEnabled: Boolean = true,
    validated: Boolean = true,
    channelReady: Boolean = true,
    channelErrored: Boolean = false
  ) = PostMessageChannelState(
    autoReconnect = autoReconnect,
    launchSettled = launchSettled,
    postMessageEnabled = postMessageEnabled,
    validated = validated,
    channelReady = channelReady,
    channelErrored = channelErrored
  )

  @Test
  fun `reconnects an open channel when opted in`() {
    assertTrue(PostMessageReconnectPolicy.shouldReconnect(state()))
  }

  @Test
  fun `never reconnects without autoReconnect`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(autoReconnect = false)))
  }

  @Test
  fun `does not reconnect before the launch settles`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(launchSettled = false)))
  }

  @Test
  fun `does not reconnect without postMessage options`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(postMessageEnabled = false)))
  }

  @Test
  fun `does not reconnect an unverified origin`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(validated = false)))
  }

  @Test
  fun `leaves the first channel to the initial request`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(channelReady = false)))
  }

  @Test
  fun `never retries a channel that failed terminally`() {
    assertFalse(PostMessageReconnectPolicy.shouldReconnect(state(channelErrored = true)))
  }
}
