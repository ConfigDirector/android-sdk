package com.configdirector.internal

import kotlinx.coroutines.delay

internal fun interface Clock {
    suspend fun waitFor(milliseconds: Long)

    companion object {
        val REAL_TIME: Clock = Clock { milliseconds -> delay(milliseconds) }
    }
}
