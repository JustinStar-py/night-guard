package ir.night.guard

/** Millisecond values. A boot change invalidates the old elapsed-realtime deadline. */
internal data class OneShotTimer(
    val wallEnd: Long,
    val elapsedEnd: Long,
    val checkpoint: Long,
    val boot: Int,
    val savedRemaining: Long,
    val duration: Long
) {
    fun sameBoot(bootCount: Int, elapsed: Long) = boot == bootCount && elapsed >= checkpoint

    fun remaining(wall: Long, elapsed: Long, bootCount: Int, suspect: Boolean): Long {
        val limit = if (savedRemaining < 0) duration else savedRemaining.coerceIn(0, duration)
        return when {
            sameBoot(bootCount, elapsed) -> elapsedEnd - elapsed
            suspect && savedRemaining >= 0 -> limit - elapsed
            else -> wallEnd - wall
        }.coerceIn(0, limit)
    }
}
