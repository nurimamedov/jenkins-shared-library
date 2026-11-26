// Test-only copy of ciHealthHelper pure logic.
static boolean isStale(long lastBeatMillis, long nowMillis, double maxAgeHours) {
    if (lastBeatMillis <= 0L) { return true }
    return (nowMillis - lastBeatMillis) > (maxAgeHours * 3600000L)
}
static boolean isStuck(long stageStartMillis, long nowMillis, double maxMinutes) {
    if (stageStartMillis <= 0L) { return false }
    return (nowMillis - stageStartMillis) > (maxMinutes * 60000L)
}

/** Pure (unit-tested): a stand needs a TTL warning if it expires within warnBeforeHours. */
static boolean ttlWarningDue(long expiresAtMillis, long nowMillis, double warnBeforeHours) {
    if (expiresAtMillis <= 0L) { return false }
    def remainingMs = expiresAtMillis - nowMillis
    return remainingMs > 0 && remainingMs <= (warnBeforeHours * 3600000L)
}
