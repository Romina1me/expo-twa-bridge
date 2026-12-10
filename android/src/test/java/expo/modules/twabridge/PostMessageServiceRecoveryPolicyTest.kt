package expo.modules.twabridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostMessageServiceRecoveryPolicyTest {

  private fun state(
    channelInterrupted: Boolean = true,
    launchSettled: Boolean = true,
    postMessageEnabled: Boolean = true,
    channelErrored: Boolean = false,
    callbackAvailable: Boolean = true,
    destroyed: Boolean = false
  ) = PostMessageServiceRecoveryState(
    channelInterrupted = channelInterrupted,
    launchSettled = launchSettled,
    postMessageEnabled = postMessageEnabled,
    channelErrored = channelErrored,
    callbackAvailable = callbackAvailable,
    destroyed = destroyed
  )

  @Test
  fun `recovers a channel interrupted by a service disconnect`() {
    assertTrue(PostMessageServiceRecoveryPolicy.shouldRecover(state()))
  }

  @Test
  fun `does not create a session when no channel was interrupted`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(channelInterrupted = false))
    )
  }

  @Test
  fun `does not recover before the launch settles`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(launchSettled = false))
    )
  }

  @Test
  fun `does not recover without postMessage options`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(postMessageEnabled = false))
    )
  }

  @Test
  fun `never retries a channel that failed terminally`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(channelErrored = true))
    )
  }

  @Test
  fun `does not recover without a callback to report the channel to`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(callbackAvailable = false))
    )
  }

  @Test
  fun `does not recover after the launcher was destroyed`() {
    assertFalse(
      PostMessageServiceRecoveryPolicy.shouldRecover(state(destroyed = true))
    )
  }
}
