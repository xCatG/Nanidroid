package com.cattailsw.nanidroid.util

import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

internal inline fun bestEffort(logger: Logger, message: String, block: () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        logger.log(Level.WARNING, message, error)
    }
}
