package com.configdirector.internal.telemetry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ValueIdsTest {

    // Derived from the algorithm every ConfigDirector SDK implements -- the first 16 bytes of the
    // SHA-384 digest, base62, zero-padded to 22 -- rather than from this implementation, so the two
    // agreeing means the port is right.
    private val knownIds = mapOf(
        "hello" to "2jbLiz7aDmQcrA8EuwSGIV",
        "world" to "510G6Y2s0lTVeSansn7khQ",
        "42" to "4MWzvhfJy9K7HJY1IKHSl4",
        "" to "1iyAr03mEvQQNyxDk93bYY",
        "no" to "0zj3oDvfmbUyN1CHCVyEBc",
        "true" to "7NyQkwV2yqpKi2D2wmyeC6",
        """{"primary":"#101010"}""" to "15QNwdfZkUXXoYNtlKMnXd",
        "a".repeat(600) to "1IBxtswzgi8jnOLAD200nt",
        "Hello, Ada" to "3wvChSvmiorCdhUeQVd5Wu",
    )

    @Test
    fun `derives the id every other SDK derives for the same value`() {
        knownIds.forEach { (value, id) ->
            assertThat(valueIdFor(value)).isEqualTo(id)
        }
    }

    @Test
    fun `is always the same width, whatever the digest starts with`() {
        val ids = (0 until 200).map { valueIdFor("value-$it") }

        assertThat(ids.map { it.length }.toSet()).containsExactly(22)
    }

    @Test
    fun `gives different values different ids`() {
        assertThat(valueIdFor("one")).isNotEqualTo(valueIdFor("two"))
    }
}
