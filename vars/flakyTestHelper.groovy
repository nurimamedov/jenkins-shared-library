import groovy.json.JsonOutput
import java.time.Instant

/**
 * flakyTestHelper — detect flaky tests. A test is flaky if it both passed and
 * failed for the SAME commit. Flaky tests are recorded in Artifactory
 * generic-dev-local/ci-metrics/flaky-tests.json and do NOT fail the MR build.
 */

/** Pure (unit-tested): a now-failing test is flaky if history has a PASS on the same commit. */
static boolean isFlaky(String currentStatus, String currentCommit, List history) {
    if (!currentCommit) { return false }
    def failed = (currentStatus ?: '').toString().toLowerCase() in ['failed', 'broken']
    if (!failed) { return false }
    return (history ?: []).any { e ->
        (e?.commit == currentCommit) && ((e?.status ?: '').toString().toLowerCase() == 'passed')
    }
}

/** Pure (unit-tested): merge newly-detected flaky ids into the stored set, return updated. */
static Map withFlaky(Map store, List newFlakyIds, String commit) {
    def m = (store ?: [:])
    (newFlakyIds ?: []).each { id -> m[id] = [commit: commit, timestamp: System.currentTimeMillis()] }
    return m
}

/** Given Allure results (list of [historyId, status, commit] + per-test history), return new flaky ids. */
def detectFlaky(script, List testRuns) {
    return (testRuns ?: []).findAll { isFlaky(it.status, it.commit, it.history ?: []) }.collect { it.historyId }
}

def loadFlakyStore(script) { return _load('flaky-tests.json') }
def saveFlakyStore(script, Map store) { _save('flaky-tests.json', store) }

def publishFlakyAnnotations(script, Map options = [:]) {
    def store = (options?.containsKey('store') ? options.store : loadFlakyStore(script)) as Map
    def payload = flakyAnnotationsPayload(store, options ?: [:])
    if (!payload.items) {
        echo 'flaky: registry mirror skipped (no flaky tests recorded)'
        return true
    }
    return _sendRegistry('POST', _registryEndpoint(options), payload, _registryLabel(options), options ?: [:])
}

/** Pure (unit-tested): convert ci-metrics/flaky-tests.json content to registry API payload. */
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

private Map _load(String rel) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    def data = [:]
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "flaky_${UUID.randomUUID()}.json"
            def code = sh(returnStdout: true, script: """set +e; curl -sS -o ${f} -w '%{http_code}' -u "\$AF_U:\$AF_P" "${url}" """).trim()
            if (code == '200' && fileExists(f)) { def t = readFile(f).trim(); if (t) { data = new groovy.json.JsonSlurperClassic().parseText(t) } }
            sh "rm -f ${f}"
        }
    } catch (Exception e) { echo "flaky: load failed (${e.message})" }
    return data ?: [:]
}
private void _save(String rel, Map data) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${rel}"
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "flaky_${UUID.randomUUID()}.json"
            writeFile file: f, text: JsonOutput.toJson(data)
            sh """set +e; curl -sS -u "\$AF_U:\$AF_P" -X PUT --data-binary @${f} "${url}" >/dev/null; rm -f ${f}"""
        }
    } catch (Exception e) { echo "flaky: save failed (${e.message})" }
}

private boolean _sendRegistry(String method, String path, Map payload, String label, Map options) {
    def base = _registryBaseUrl(options)
    if (!base) {
        return _handleRegistryFailure('flaky: registry mirror URL is not configured', options)
    }
    def cred = _registryCredential(options)
    if (!cred) {
        return _handleRegistryFailure('flaky: registry mirror credential is not configured', options)
    }

    def payloadFile = "flaky_registry_${UUID.randomUUID()}.json"
    def responseFile = "flaky_registry_${UUID.randomUUID()}.response"
    def httpCodeFile = "flaky_registry_${UUID.randomUUID()}.http"
    def url = "${base}${path}"
    def success = true
    try {
        writeFile file: payloadFile, text: JsonOutput.toJson(payload ?: [:])
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_TOKEN')]) {
            def curlExit = sh(
                returnStatus: true,
                label: label,
                script: """
                    set +e
                    http_code=\$(curl --silent --show-error \\
                        --max-time ${_shellQuote(_registryTimeout(options))} \\
                        -o ${_shellQuote(responseFile)} \\
                        -w '%{http_code}' \\
                        -H 'Content-Type: application/json' \\
                        -H "Authorization: Bearer \$REGISTRY_TOKEN" \\
                        -X ${_shellQuote(method)} \\
                        --data @${_shellQuote(payloadFile)} \\
                        ${_shellQuote(url)})
                    curl_exit=\$?
                    printf '%s' "\$http_code" > ${_shellQuote(httpCodeFile)}
                    exit \$curl_exit
                """.stripIndent()
            )
            def httpCode = fileExists(httpCodeFile) ? readFile(httpCodeFile).trim() : ''
            def responseBody = fileExists(responseFile) ? readFile(responseFile).trim() : ''
            if (curlExit != 0) {
                success = _handleRegistryFailure("flaky: registry mirror curl failed with exit code ${curlExit}: ${responseBody.take(500)}", options)
            } else if (!(httpCode ==~ /2\d\d/)) {
                success = _handleRegistryFailure("flaky: registry mirror returned HTTP ${httpCode ?: 'unknown'}: ${responseBody.take(500)}", options)
            }
        }
    } finally {
        sh returnStatus: true, script: "rm -f ${_shellQuote(payloadFile)} ${_shellQuote(responseFile)} ${_shellQuote(httpCodeFile)}"
    }
    return success
}

private String _registryBaseUrl(Map options) {
    def explicit = _optionText(options, 'registryUrl', '')
    if (explicit) {
        return _trimTrailingSlash(explicit)
    }
    def configured = _configValue('mockstand.flaky_mirror.url', '') ?: _configValue('mockstand.test_insights.url', '') ?: _configValue('mockstand.registry.url', '')
    return _trimTrailingSlash(configured)
}

private String _registryCredential(Map options) {
    def explicit = _optionText(options, 'credentialId', '')
    if (explicit) {
        return explicit
    }
    return _configValue('mockstand.flaky_mirror.credential', '') ?:
        _configValue('mockstand.test_insights.credential', '') ?:
        _configValue('mockstand.registry.credential', 'alpha_tech_user_username_with_password')
}

private String _registryTimeout(Map options) {
    _optionText(options, 'timeoutSec', '') ?: _configValue('mockstand.flaky_mirror.timeout_sec', '') ?: _configValue('mockstand.registry.timeout_sec', '5')
}

private String _registryEndpoint(Map options) {
    _optionText(options, 'endpoint', '/api/test-runs/flaky/bulk')
}

private String _registryLabel(Map options) {
    _optionText(options, 'curlLabel', 'mirror flaky tests to registry')
}

private boolean _handleRegistryFailure(String message, Map options) {
    if (_registryFailOpen(options)) {
        echo "WARNING: ${message}"
        return false
    }
    error message
    return false
}

private boolean _registryFailOpen(Map options) {
    def explicit = _optionText(options, 'failOpen', '')
    if (explicit) {
        return _parseBoolean(explicit)
    }
    def configured = _configValue('mockstand.flaky_mirror.fail_open', '')
    return configured ? _parseBoolean(configured) : true
}

private String _configValue(String key, String defaultValue = '') {
    try {
        return configHelper.get(this, key, defaultValue)
    } catch (Exception ignored) {
        return defaultValue
    }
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

private static boolean _parseBoolean(Object value) {
    value?.toString()?.trim()?.toLowerCase() in ['1', 'true', 'yes', 'y', 'on']
}

private static String _trimTrailingSlash(String value) {
    (value ?: '').replaceAll('/+$', '')
}

private static String _shellQuote(String value) {
    "'" + (value ?: '').replace("'", "'\"'\"'") + "'"
}
