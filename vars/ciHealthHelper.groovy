import groovy.json.JsonOutput

/**
 * ciHealthHelper — heartbeats for critical cron jobs and stuck-stage detection.
 * Heartbeats in Artifactory generic-dev-local/ci-metrics/heartbeats/<name>.json.
 */

/** Pure (unit-tested): a heartbeat is stale if older than maxAgeHours. */
static boolean isStale(long lastBeatMillis, long nowMillis, double maxAgeHours) {
    if (lastBeatMillis <= 0L) { return true }
    return (nowMillis - lastBeatMillis) > (maxAgeHours * 3600000L)
}

/** Pure (unit-tested): a stage is stuck if it has been running longer than maxMinutes. */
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

def recordHeartbeat(script, String name) {
    _save("heartbeats/${name}.json", [name: name, timestamp: System.currentTimeMillis()])
}

def getHeartbeat(script, String name) {
    def d = _load("heartbeats/${name}.json")
    return (d?.timestamp ?: 0L) as long
}

private Map _load(String rel) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    def data = [:]
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "hb_${UUID.randomUUID()}.json"
            def code = sh(returnStdout: true, script: """set +e; curl -sS -o ${f} -w '%{http_code}' -u "\$AF_U:\$AF_P" "${url}" """).trim()
            if (code == '200' && fileExists(f)) { def t = readFile(f).trim(); if (t) { data = new groovy.json.JsonSlurperClassic().parseText(t) } }
            sh "rm -f ${f}"
        }
    } catch (Exception e) { echo "ciHealth: load ${rel} failed (${e.message})" }
    return data ?: [:]
}

private void _save(String rel, Map data) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "hb_${UUID.randomUUID()}.json"
            writeFile file: f, text: JsonOutput.toJson(data)
            sh """set +e; curl -sS -u "\$AF_U:\$AF_P" -X PUT --data-binary @${f} "${url}" >/dev/null; rm -f ${f}"""
        }
    } catch (Exception e) { echo "ciHealth: save ${rel} failed (${e.message})" }
}
