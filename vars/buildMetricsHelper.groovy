import groovy.json.JsonOutput

/**
 * buildMetricsHelper — record successful build durations and alert on regressions.
 * History per key in Artifactory generic-dev-local/ci-metrics/build-times/<key>.json
 * ({ "durations": [ms, ...] }, last N kept).
 */

/** Pure (unit-tested): nearest-rank percentile of a list of numbers. */
static double percentile(List values, double pct) {
    if (!values) { return 0d }
    def sorted = values.collect { (it as double) }.sort()
    if (sorted.size() == 1) { return sorted[0] }
    def rank = (int) Math.ceil((pct / 100.0d) * sorted.size())
    def idx = Math.min(Math.max(rank - 1, 0), sorted.size() - 1)
    return sorted[idx]
}

/** Pure (unit-tested): regression iff enough samples and duration > P95 * factor. */
static boolean isRegression(List history, long durationMs, double factor = 1.3d) {
    if (history == null || history.size() < 5) { return false }
    def p95 = percentile(history, 95.0d)
    return p95 > 0 && durationMs > (p95 * factor)
}

/** Append this build's duration (keep last N) and return the PRIOR history. */
def recordAndGetHistory(script, String key, long durationMs, int keep = 30) {
    def data = _load("build-times/${key}.json")
    def history = (data?.durations ?: []) as List
    def prior = new ArrayList(history)
    history << durationMs
    if (history.size() > keep) { history = history[(history.size() - keep)..-1] }
    _save("build-times/${key}.json", [durations: history])
    return prior
}

private Map _load(String rel) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    def data = [:]
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "bm_${UUID.randomUUID()}.json"
            def code = sh(returnStdout: true, script: """set +e; curl -sS -o ${f} -w '%{http_code}' -u "\$AF_U:\$AF_P" "${url}" """).trim()
            if (code == '200' && fileExists(f)) { def t = readFile(f).trim(); if (t) { data = new groovy.json.JsonSlurperClassic().parseText(t) } }
            sh "rm -f ${f}"
        }
    } catch (Exception e) { echo "buildMetrics: load ${rel} failed (${e.message})" }
    return data ?: [:]
}

private void _save(String rel, Map data) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "bm_${UUID.randomUUID()}.json"
            writeFile file: f, text: JsonOutput.toJson(data)
            sh """set +e; curl -sS -u "\$AF_U:\$AF_P" -X PUT --data-binary @${f} "${url}" >/dev/null; rm -f ${f}"""
        }
    } catch (Exception e) { echo "buildMetrics: save ${rel} failed (${e.message})" }
}
