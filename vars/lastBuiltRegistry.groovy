import groovy.json.JsonOutput

/**
 * lastBuiltRegistry — dedupe concurrent daily builds of the same core commit.
 *
 * Two daily stands on the same ALPHA/BETA core commit would otherwise each trigger a
 * full product build for the identical commit (racing on ~/.m2, duplicate artifacts).
 * This records the last-built commit per product+branch in Artifactory and reuses it
 * if a fresh build of the same commit already exists.
 *
 * Registry files: generic-dev-local/ci-metrics/last-built/
 *   <product>-<branch>.json        smart-build baseline, written by standardProductBuild
 *   <product>-<branch>-<job>.json  buildOrReuse: last SUCCESS of that downstream job
 *   { "commit": "<sha>", "buildNumber": 42, "timestamp": <epochMillis> }
 *
 * The two kinds must not share a file: a successful inner build_for_push run would
 * otherwise mark the commit as built even when the Build_Full around it failed, and
 * smoke would skip Build_Full for that commit.
 */

/** Pure reuse decision — unit-tested. Reuse iff same commit and recorded within maxAgeHours. */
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

/** Registry slot of a downstream job: the last segment of its path, e.g. 'Build_Full'. */
static String jobKind(String jobName) {
    def parts = (jobName ?: '').tokenize('/')
    def leaf = parts ? parts[-1].trim() : ''
    return leaf ? leaf.replaceAll('[^A-Za-z0-9._-]', '-') : 'downstream'
}

/** Empty kind is the smart-build baseline file; keep its name so existing baselines stay valid. */
static String registryFileName(String product, String branch, String kind) {
    def safeBranch = (branch ?: 'unknown').replaceAll('[^A-Za-z0-9._-]', '-')
    def suffix = kind ? "-${kind.replaceAll('[^A-Za-z0-9._-]', '-')}" : ''
    return "${product}-${safeBranch}${suffix}.json"
}

/** Only a fully green downstream run may be reused; UNSTABLE/FAILURE/ABORTED are rebuilt. */
static boolean shouldRecord(String result) {
    return result == 'SUCCESS'
}

private String _registryUrl(String product, String branch, String kind = '') {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    return "${base}/generic-dev-local/ci-metrics/last-built/${registryFileName(product, branch, kind)}"
}

private String _artifactoryCred() {
    return configHelper.credential(this, 'artifactory') ?: 'beta_tech_user_username_with_password'
}

private Map _gitlabLockConfig(String product) {
    def p = (product ?: '').toLowerCase().contains('beta') ? 'beta' : 'alpha'
    return [
        projectId   : configHelper.get(this, "gitlab.${p}_core.project_id", p == 'beta' ? '1002' : '1001'),
        credentialId: configHelper.get(this, "gitlab.${p}_core.token_credential", p == 'beta' ? 'gitlab_beta_tech_user_access_token_rev' : 'gitlab_alpha_token')
    ]
}

def getLastBuiltCommit(script, String product, String branch, String kind = '') {
    def url = _registryUrl(product, branch, kind)
    def result = null
    try {
        withCredentials([usernamePassword(credentialsId: _artifactoryCred(), usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "lastbuilt_${UUID.randomUUID()}.json"
            def code = sh(returnStdout: true, script: """set +e; curl -sS -o ${f} -w '%{http_code}' -u "\$AF_U:\$AF_P" "${url}" """).trim()
            if (code == '200' && fileExists(f)) {
                def txt = readFile(f).trim()
                if (txt) { result = new groovy.json.JsonSlurperClassic().parseText(txt) }
            }
            sh "rm -f ${f}"
        }
    } catch (Exception e) {
        echo "lastBuiltRegistry: could not read registry for ${product}/${branch} (${e.class.simpleName}: ${e.message}); will build."
    }
    return result
}

def recordBuiltCommit(script, String product, String branch, String commit, int buildNumber, String kind = '') {
    def url = _registryUrl(product, branch, kind)
    try {
        withCredentials([usernamePassword(credentialsId: _artifactoryCred(), usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "lastbuilt_${UUID.randomUUID()}.json"
            writeFile file: f, text: JsonOutput.toJson([commit: commit, buildNumber: buildNumber, timestamp: System.currentTimeMillis()])
            sh """set +e; curl -sS -u "\$AF_U:\$AF_P" -X PUT --data-binary @${f} "${url}" >/dev/null; rm -f ${f}"""
        }
    } catch (Exception e) {
        echo "lastBuiltRegistry: could not write registry for ${product}/${branch} (${e.class.simpleName}: ${e.message})."
    }
}

/**
 * Build the downstream job, or reuse a recent identical-commit build.
 * args: product, branch, commit, jobName, buildParams, maxAgeHours (default 24)
 * The record lives in the jobName's own slot (see jobKind) and is written only for SUCCESS.
 */
def buildOrReuse(script, Map args) {
    def kind = jobKind(args.jobName as String)
    def inner = {
        def existing = getLastBuiltCommit(script, args.product, args.branch, kind)
        if (shouldReuse(existing, args.commit, (args.maxAgeHours ?: 24) as int, System.currentTimeMillis())) {
            echo "lastBuiltRegistry: REUSE ${args.product}@${(args.commit ?: '').take(12)} — already built in ${kind} #${existing.buildNumber}; skipping duplicate build."
            return [buildNumber: existing.buildNumber, reused: true, buildUrl: '']
        }
        def res = build(job: args.jobName, parameters: (args.buildParams ?: []), wait: true)
        if (args.commit && shouldRecord(res.result as String)) {
            recordBuiltCommit(script, args.product, args.branch, args.commit, res.number as int, kind)
        } else if (args.commit) {
            echo "lastBuiltRegistry: ${kind} #${res.number} finished ${res.result}; not recorded for reuse."
        }
        return [buildNumber: res.number, reused: false, buildUrl: res.absoluteUrl ?: '']
    }
    // Atomic across concurrent daily jobs: ciLock uses lockable-resources when present and a
    // GitLab project variable otherwise. Keep the LASTBUILT_* key so in-flight leases still match.
    def cfg = _gitlabLockConfig(args.product as String)
    return ciLock.withLock(this, [
        resource    : "lastbuilt-${args.product}-${(args.branch ?: 'unknown')}",
        variableKey : lockVariableKey(args.product as String, args.branch as String),
        projectId   : cfg.projectId,
        credentialId: cfg.credentialId,
        waitSeconds : args.lockWaitSeconds ?: configHelper.get(this, 'lastbuilt.lock.wait_seconds', '180'),
        pollSeconds : args.lockPollSeconds ?: configHelper.get(this, 'lastbuilt.lock.poll_seconds', '5'),
        staleMinutes: args.lockStaleMinutes ?: configHelper.get(this, 'lastbuilt.lock.stale_minutes', '180')
    ]) { inner() }
}
