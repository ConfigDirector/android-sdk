package com.configdirector.internal.transport

import com.configdirector.ConfigDirectorException

/** The connection to the ConfigDirector server failed, carrying the HTTP status when there was one. */
internal class ConnectionFailedException(
    message: String,
    val isUnrecoverable: Boolean,
    val statusCode: Int? = null,
    cause: Throwable? = null,
) : ConfigDirectorException(message, cause)

internal class ConnectionRejectedException(
    message: String,
    val statusCode: Int,
) : ConfigDirectorException(message, null)
