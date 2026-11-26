// Test-only copy of buildMetricsHelper pure logic.
static double percentile(List values, double pct) {
    if (!values) { return 0d }
    def sorted = values.collect { (it as double) }.sort()
    if (sorted.size() == 1) { return sorted[0] }
    def rank = (int) Math.ceil((pct / 100.0d) * sorted.size())
    def idx = Math.min(Math.max(rank - 1, 0), sorted.size() - 1)
    return sorted[idx]
}
static boolean isRegression(List history, long durationMs, double factor = 1.3d) {
    if (history == null || history.size() < 5) { return false }
    def p95 = percentile(history, 95.0d)
    return p95 > 0 && durationMs > (p95 * factor)
}
