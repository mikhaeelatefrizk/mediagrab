package com.mikhaeel.mediagrab.update

import java.io.IOException

/** HTTP statuses worth a quick WorkManager retry (timeout, throttling, GitHub/CDN 5xx). */
internal fun isTransientHttpCode(code: Int): Boolean =
    code == 408 || code == 429 || code >= 500

/** A network/HTTP failure that UpdateWorker retries after a short backoff. */
internal class TransientUpdateException(message: String) : IOException(message)
