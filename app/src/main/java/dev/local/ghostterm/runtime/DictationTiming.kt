package dev.local.ghostterm.runtime

internal fun markDictation(stage: String) {
    val stamp = android.os.SystemClock.elapsedRealtimeNanos()
    android.util.Log.i("GTLatency", "$stamp $stage")
}
