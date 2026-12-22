package app.fastgrab.ui

import java.util.Locale

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "${maxOf(bytes, 0)} B"
    var value = bytes / 1024.0
    for (unit in listOf("KB", "MB", "GB")) {
        if (value < 1000) return String.format(Locale.ROOT, if (value < 10) "%.1f %s" else "%.0f %s", value, unit)
        value /= 1024
    }
    return String.format(Locale.ROOT, "%.1f TB", value)
}

fun formatLeft(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s left"
    seconds < 3600 -> "${seconds / 60} min left"
    seconds < 86_400 -> "${seconds / 3600} h ${seconds % 3600 / 60} min left"
    else -> "over a day left"
}

fun formatDuration(seconds: Long): String {
    val rest = String.format(Locale.ROOT, "%02d:%02d", seconds % 3600 / 60, seconds % 60)
    return if (seconds >= 3600) "${seconds / 3600}:$rest" else rest.removePrefix("0")
}
