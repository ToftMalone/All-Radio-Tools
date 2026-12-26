package com.allnetworktools.ui.pages.sdr

import java.util.concurrent.BlockingQueue

/**
 * Runs [decode] on [buf], then hands [buf] back to this pool, even when the decoder fails on it: [dspStep] swallows the
 * failure, so a buffer not returned here would be lost for good, and the tool would go deaf once the pool runs dry.
 */
internal inline fun <T> BlockingQueue<ByteArray>.lend(buf: ByteArray, decode: () -> T): T =
    try { decode() } finally { offer(buf) }
