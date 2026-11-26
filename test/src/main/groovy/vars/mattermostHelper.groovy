// Test-only copy of mattermostHelper's PURE dedup logic (the full helper needs a Jenkins
// runtime and carries @Library, so only the unit-testable methods are mirrored). See HelperDriftSpec.

static def compactTestReportLines(Map config) {
    def lines = [
        "${config.icon} **${config.testLabel}: ${config.label}** | ⏱ ${config.duration ?: 'N/A'}",
        "ALPHA `${config.alphaVersion ?: '?'}` · BETA `${config.betaVersion ?: '?'}` · Tests `${config.testBranch ?: '?'}`",
        "[Отчёт](${config.reportUrl}) · [Сборка](${config.buildLink})"
    ]
    def dashboardRunUrl = config.dashboardRunUrl?.toString()?.trim()
    if (dashboardRunUrl) {
        lines << "Dashboard: ${dashboardRunUrl}"
    }
    return lines
}

static boolean _shouldSuppress(Map cache, String dedupeKey, String status) {
    if (!dedupeKey) { return false }
    def entry = (cache ?: [:])[dedupeKey]
    return entry instanceof Map && entry['status'] == status
}

static Map _withRecorded(Map cache, String dedupeKey, String status) {
    def m = (cache ?: [:])
    m[dedupeKey] = [status: status, timestamp: System.currentTimeMillis()]
    return m
}

static int bumpFailure(Map counts, String mrId) {
    if (!mrId) { return 0 }
    def n = (((counts ?: [:])[mrId] ?: 0) as int) + 1
    counts[mrId] = n
    return n
}

static Map clearFailure(Map counts, String mrId) {
    def m = (counts ?: [:])
    if (mrId) { m.remove(mrId) }
    return m
}

/** Pure: rate-limit decision. [allowed, timestamps]. */
static Map applyRateLimit(List priorMillis, long nowMillis, int maxPerWindow, long windowMs) {
    def recent = (priorMillis ?: []).collect { it as long }.findAll { (nowMillis - it) < windowMs && (nowMillis - it) >= 0 }
    boolean allowed = recent.size() < maxPerWindow
    if (allowed) { recent << nowMillis }
    return [allowed: allowed, timestamps: recent]
}

static String channelHandle(String channel) {
    def value = (channel ?: '').trim()
    if (!value || value.startsWith('@') || value in ['__webhook_default__', 'webhook-default', 'default']) {
        return value
    }
    return value.replaceFirst('^[#~]', '').toLowerCase().replaceAll('[^a-z0-9_-]', '')
}

static boolean hasTimerCause(List causes) {
    return (causes ?: []).any { cause ->
        def type = cause instanceof Map ? cause.get('_class') : null
        type == 'hudson.triggers.TimerTrigger$TimerTriggerCause' ||
            type == 'org.jenkinsci.plugins.parameterizedscheduler.ParameterizedTimerTriggerCause'
    }
}

static String redactWebhookId(String text) {
    return (text ?: '').replaceAll('incoming webhook [a-z0-9]{26}', 'incoming webhook <redacted>')
}
