package com.example.voice.util

import com.google.firebase.Timestamp
import kotlin.math.max

/*
 helper for formatting a firestore timestamp into a compact relative time label

 this function aims to produce short english friendly labels used in the ui
 examples include 1 s ago 5 m ago 2 h ago 3 d ago 1 week ago 2 months ago 1 year ago

 design notes
 - uses system current time to compute the delta this keeps labels consistent with device clock
 - negative deltas are clamped to zero to avoid showing negative times when clocks briefly disagree
 - thresholds use common approximations 60 seconds per minute 60 minutes per hour 24 hours per day
 - weeks use 7 day buckets months use 30 day approximation years use 365 day approximation
 - strings are hard coded in english to match app language choices and to keep formatting stable
 - function returns an empty string for a null timestamp so callers can choose fallback ui
*/
fun formatRelativeTime(ts: Timestamp?): String {
    // null safe handling caller may pass null for newly created local objects
    if (ts == null) return ""

    // current device time in millis
    val now = System.currentTimeMillis()

    // convert firestore timestamp to millis
    val then = ts.toDate().time

    // compute seconds difference and clamp at zero to avoid negative output
    var seconds = max(0L, (now - then) / 1000L)

    // under one minute show seconds
    if (seconds < 60L) return "${seconds} s ago"

    // under one hour show minutes
    val minutes = seconds / 60L
    if (minutes < 60L) return "${minutes} m ago"

    // under one day show hours
    val hours = minutes / 60L
    if (hours < 24L) return "${hours} h ago"

    // under one week show days
    val days = hours / 24L
    if (days < 7L) return "${days} d ago"

    // under one month show weeks approximated by 7 day buckets
    val weeks = days / 7L
    if (weeks < 4L) return if (weeks == 1L) "1 week ago" else "${weeks} weeks ago"

    // under one year show months approximated by 30 day buckets
    val months = days / 30L
    if (months < 12L) return if (months == 1L) "1 month ago" else "${months} months ago"

    // fallback to years approximated by 365 day buckets
    val years = days / 365L
    return if (years <= 1L) "1 year ago" else "${years} years ago"
}
