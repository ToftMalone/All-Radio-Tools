package com.allnetworktools.util

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** The UTC times of every exported file: 2026-10-06T14:32:05Z. A new one each call, as it is not thread-safe. */
fun isoUtc(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }

/** A CSV field, quoted when it holds a separator, a quote or a line break. */
fun csvQuote(s: String): String =
    if (s.any { it == ',' || it == ';' || it == '\t' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
