package com.p2p.meshify.core.common.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Thread-safe formatter for message timestamps.
 * Format: "hh:mm a" (e.g., "02:30 PM") using US locale.
 * DateTimeFormatter is immutable and thread-safe, unlike SimpleDateFormat.
 */
private val messageTimeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("hh:mm a", Locale.US)

/**
 * Formats a Unix timestamp (in milliseconds) to a human-readable time string.
 *
 * @param timestamp Unix timestamp in milliseconds.
 * @return Formatted time string in "hh:mm a" format, e.g., "02:30 PM".
 */
fun formatMessageTime(timestamp: Long): String {
    val zonedDateTime = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())
    return messageTimeFormatter.format(zonedDateTime)
}
