// Test-only copy of lastBuiltRegistry's PURE reuse decision (the I/O methods need a
// Jenkins runtime). See HelperDriftSpec.
static boolean shouldReuse(Map existing, String commit, int maxAgeHours, long nowMillis) {
    if (!existing || !commit) { return false }
    if (existing.get('commit') != commit) { return false }
    def ts = (existing.get('timestamp') ?: 0L) as long
    if (ts <= 0L) { return false }
    def ageHours = (nowMillis - ts) / 3600000.0
    return ageHours >= 0 && ageHours < maxAgeHours
}

static String lockVariableKey(String product, String branch) {
    def raw = "LASTBUILT_${product ?: 'unknown'}_${branch ?: 'unknown'}"
    def safe = raw.toUpperCase().replaceAll('[^A-Z0-9_]', '_').replaceAll('_+', '_')
    return safe.take(240)
}

static String jobKind(String jobName) {
    def parts = (jobName ?: '').tokenize('/')
    def leaf = parts ? parts[-1].trim() : ''
    return leaf ? leaf.replaceAll('[^A-Za-z0-9._-]', '-') : 'downstream'
}

static String registryFileName(String product, String branch, String kind) {
    def safeBranch = (branch ?: 'unknown').replaceAll('[^A-Za-z0-9._-]', '-')
    def suffix = kind ? "-${kind.replaceAll('[^A-Za-z0-9._-]', '-')}" : ''
    return "${product}-${safeBranch}${suffix}.json"
}

static boolean shouldRecord(String result) {
    return result == 'SUCCESS'
}
