package com.example.voice.util

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/*
 compact count formatter for ui labels and list items

 this file contains a small helper that turns numeric counts into
 compact human readable strings like 12 1k 1 1k 10.1k 1m 1b

 design goals
 - produce short strings that fit inside list item badges and chips
 - use truncation not rounding to avoid showing inflated counts after small increases
 - keep suffixes simple and ascii safe k m b
 - use en us formatting for the decimal fraction to ensure dot separator
 - avoid negative values by coercing to zero to prevent confusing output
*/

// public convenience overload for int inputs
fun formatCompactCount(count: Int): String = formatCompactCount(count.toLong())

// core formatter for long counts
fun formatCompactCount(count: Long): String {
    // coerce negative inputs to zero this keeps ui stable when data sources report temporary negatives
    val n = count.coerceAtLeast(0L)

    // if the value is small just return the raw number to avoid clutter
    if (n < 1000L) return n.toString()

    // choose the divisor and suffix based on the magnitude
    // thousands use k millions use m billions use b
    val (div, suffix) = when {
        n < 1_000_000L -> 1_000L to "k"
        n < 1_000_000_000L -> 1_000_000L to "m"
        else -> 1_000_000_000L to "b"
    }

    // compute the reduced value for display
    val value = n.toDouble() / div.toDouble()

    // decide whether to show a decimal place
    // show one decimal for values less than 100 so 1.1k 10.1k 99.9k are possible
    val useOneDecimal = value < 100.0

    return if (useOneDecimal) {
        // truncate to one decimal place do not round
        // truncation ensures values like 10999 become 10.9k instead of 11.0k
        val truncated = floor(value * 10.0) / 10.0

        // if truncated is effectively an integer then drop the decimal
        // small epsilon comparison accounts for floating point imprecision
        if (abs(truncated - truncated.toLong().toDouble()) < 1e-9) {
            "${truncated.toLong()}$suffix"
        } else {
            // format with exactly one decimal digit using a stable locale
            // using locale us keeps the decimal separator as dot
            "${String.format(Locale.US, "%.1f", truncated)}$suffix"
        }
    } else {
        // for large values just show the integer portion for compactness
        "${floor(value).toLong()}$suffix"
    }
}
