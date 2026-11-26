// Test-only copy of flakyTestHelper pure logic.
import java.time.Instant
static boolean isFlaky(String currentStatus, String currentCommit, List history) {
    if (!currentCommit) { return false }
    def failed = (currentStatus ?: '').toString().toLowerCase() in ['failed', 'broken']
    if (!failed) { return false }
    return (history ?: []).any { e -> (e?.commit == currentCommit) && ((e?.status ?: '').toString().toLowerCase() == 'passed') }
}
static Map withFlaky(Map store, List newFlakyIds, String commit) {
    def m = (store ?: [:])
    (newFlakyIds ?: []).each { id -> m[id] = [commit: commit, timestamp: System.currentTimeMillis()] }
    return m
}
Map flakyAnnotationsPayload(Map store, Map options = [:]) {
    def source = _optionText(options, 'source', 'alpha-ci')
    def label = _optionText(options, 'label', 'Known flaky')
    def severity = _optionText(options, 'severity', 'warn')
    def items = (store ?: [:]).collect { historyKey, meta ->
        def key = historyKey?.toString()?.trim()
        if (!key) {
            return null
        }
        def details = meta instanceof Map ? meta : [:]
        def commit = details.commit?.toString()?.trim()
        def reason = _optionText(options, 'reason', commit ? "Detected flaky on commit ${commit}" : 'Mirrored from CI flaky list')
        def item = [
            historyKey: key,
            label: label,
            reason: reason,
            source: source,
            severity: severity,
            updatedAtUtc: _timestampToUtc(details.timestamp)
        ]
        def sourceUrl = _optionText(options, 'sourceUrl', '')
        if (sourceUrl) {
            item.sourceUrl = sourceUrl
        }
        return item
    }.findAll { it != null }
    return [items: items]
}
String _optionText(Map options, String key, Object defaultValue) {
    def value = options?.get(key)
    def text = value?.toString()?.trim()
    return text ? text : defaultValue?.toString()
}
String _timestampToUtc(Object value) {
    if (value instanceof Number) {
        return Instant.ofEpochMilli(value.longValue()).toString()
    }
    def text = value?.toString()?.trim()
    return text && text ==~ /\d+/ ? Instant.ofEpochMilli(text.toLong()).toString() : null
}
