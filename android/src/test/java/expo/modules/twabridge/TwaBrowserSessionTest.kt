package expo.modules.twabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TwaBrowserSessionTest {
  @Test
  fun usesIdlessSessionWithoutRequestingAnId() {
    val primary = Any()
    var withIdCalls = 0

    val created = TwaBrowserSession.createSessionCompat(
      newSessionWithoutId = { primary },
      newSessionWithId = {
        withIdCalls += 1
        Any()
      },
      nextSessionId = { 123 }
    )

    assertSame(primary, created)
    assertEquals(0, withIdCalls)
  }

  @Test
  fun fallsBackToUniqueIdWhenIdlessSessionReturnsNull() {
    val requestedIds = mutableListOf<Int>()
    val fallback = Any()
    var nextId = 500

    val created = TwaBrowserSession.createSessionCompat(
      newSessionWithoutId = { null },
      newSessionWithId = { id ->
        requestedIds.add(id)
        fallback
      },
      nextSessionId = { nextId++ }
    )

    assertSame(fallback, created)
    assertEquals(listOf(500), requestedIds)
  }

  @Test
  fun fallsBackWhenIdlessSessionThrows() {
    val requestedIds = mutableListOf<Int>()
    val fallback = Any()

    val created = TwaBrowserSession.createSessionCompat(
      newSessionWithoutId = { throw IllegalStateException("id-less session refused") },
      newSessionWithId = { id ->
        requestedIds.add(id)
        fallback
      },
      nextSessionId = { 77 }
    )

    assertSame(fallback, created)
    assertEquals(listOf(77), requestedIds)
  }

  @Test
  fun returnsNullWhenFallbackThrowsOrReturnsNull() {
    val thrown = TwaBrowserSession.createSessionCompat(
      newSessionWithoutId = { null },
      newSessionWithId = { throw IllegalStateException("session refused") },
      nextSessionId = { 9 }
    )
    val missing = TwaBrowserSession.createSessionCompat<String>(
      newSessionWithoutId = { null },
      newSessionWithId = { null },
      nextSessionId = { 10 }
    )

    assertNull(thrown)
    assertNull(missing)
  }

  @Test
  fun nonPositiveFallbackIdsAreNeverPassedToTheBrowser() {
    var withIdCalls = 0

    val created = TwaBrowserSession.createSessionCompat(
      newSessionWithoutId = { null },
      newSessionWithId = {
        withIdCalls += 1
        "session"
      },
      nextSessionId = { 0 }
    )

    assertNull(created)
    assertEquals(0, withIdCalls)
  }

  @Test
  fun defaultFallbackIdsArePositiveAndUniquePerAttempt() {
    val requestedIds = mutableListOf<Int>()

    repeat(3) {
      TwaBrowserSession.createSessionCompat(
        newSessionWithoutId = { null },
        newSessionWithId = { id ->
          requestedIds.add(id)
          null
        }
      )
    }

    assertEquals(3, requestedIds.size)
    assertTrue(requestedIds.all { it > 0 })
    assertEquals(requestedIds.size, requestedIds.toSet().size)
    assertEquals(requestedIds[0] + 1, requestedIds[1])
    assertEquals(requestedIds[1] + 1, requestedIds[2])
  }
}
