import groovy.json.JsonSlurperClassic

@groovy.transform.Field
def version = '1.0'

// machine-confirmed regression signal for the integration run.
//
// Flow (wired into executeIntegrationTests around the existing retryFlakyTests):
//   writeRetryable()  -> diff this run's failed tests against the baseline (test_results
//                        report); the NEW ones (real candidates, not chronic red) are written
//                        as Class#method into retryable-failures.txt.
//   <retryFlakyTests> -> the existing dormant hook reruns exactly those on the same stand.
//   confirm()         -> re-read the results; a candidate is a CONFIRMED_REGRESSION only when
//                        the rerun produced a NEWER result for it and that result still fails.
//                        No newer result (rerun did not execute it) => UNCONFIRMED, never
//                        confirmed: the count drives the stand keep/reap policy, so the safe
//                        default on a broken rerun is "not confirmed".
//
// Identity: allure historyId (unique per parameterized invocation), falling back to fullName.
// fullName alone is shared by every invocation of a @ParameterizedTest, so it cannot tell
// which invocation the "latest" result belongs to.
//
// Decision logic is pure + unit-tested; orchestration only does IO (sh/python extract,
// copyArtifacts, writeFile). Python just dumps raw fields to JSON — no logic there.

// ---------- pure helpers (unit-tested) ----------

String labelValue(List labels, String name) {
    def m = (labels ?: []).find { (it?.name ?: '').toString() == name }
    return m ? (m.value ?: '').toString() : ''
}

// distinct failed fullNames from a list of described result maps
Set failedSet(List described) {
    return (described ?: []).findAll { (it?.status) == 'failed' && it?.fullName }
        .collect { it.fullName.toString() } as Set
}

// new regressions = current failed minus baseline failed/broken
Set newRegressions(Set currentFailed, Set baselineFailed) {
    return ((currentFailed ?: [] as Set) - (baselineFailed ?: [] as Set)) as Set
}

// Test method name for surefire, derived from fullName ("<testClass>.<method>").
// The allure testMethod label is NOT used: the autotests overwrite it with the display name
// (AllureDisplayNameExtension), which is not a valid -Dtest token.
String methodName(String fullName, String testClass) {
    if (!fullName || !testClass || !fullName.startsWith(testClass + '.')) {
        return ''
    }
    def method = fullName.substring(testClass.length() + 1)
    return (method ==~ /[A-Za-z_$][A-Za-z0-9_$]*/) ? method : ''
}

// maven -Dtest tokens (Class#method) for the regression fullNames
List mavenFilters(List described, Set regressionFullNames) {
    def byName = [:]
    (described ?: []).each { if (it?.fullName) byName[it.fullName.toString()] = it }
    def out = []
    (regressionFullNames ?: []).each { fn ->
        def d = byName[fn.toString()]
        def tc = d ? labelValue(d.labels as List, 'testClass') : ''
        def tm = methodName(fn.toString(), tc)
        if (tc && tm) {
            out << "${tc}#${tm}".toString()
        }
    }
    return out.unique()
}

// surefire -Dtest value: methods grouped per class as Class#a+b, classes comma-separated
String surefireSelector(List filters) {
    def byClass = [:]
    (filters ?: []).each { f ->
        def parts = f.toString().split('#', 2)
        if (parts.size() == 2 && parts[0] && parts[1]) {
            if (!byClass.containsKey(parts[0])) {
                byClass[parts[0]] = []
            }
            if (!byClass[parts[0]].contains(parts[1])) {
                byClass[parts[0]] << parts[1]
            }
        }
    }
    return byClass.collect { cls, methods -> "${cls}#${methods.join('+')}".toString() }.join(',')
}

// identity of one result: historyId (per parameterized invocation), else fullName
String identity(Map d) {
    return (d?.historyId ?: d?.fullName ?: '').toString()
}

// candidates to confirm: identity -> [fullName, lastStart]. lastStart is the newest result
// start seen for that identity BEFORE the rerun; only a result newer than it proves a rerun.
Map candidateIndex(List described, Set regressionFullNames) {
    def names = (regressionFullNames ?: []).collect { it.toString() } as Set
    def out = [:]
    (described ?: []).each { d ->
        def fn = d?.fullName?.toString()
        if (!fn || d.status != 'failed' || !names.contains(fn)) {
            return
        }
        out[identity(d as Map)] = [fullName: fn, lastStart: 0L]
    }
    (described ?: []).each { d ->
        def entry = out[identity(d as Map)]
        if (entry != null) {
            long start = (d.start ?: 0) as long
            if (start > (entry.lastStart as long)) {
                entry.lastStart = start
            }
        }
    }
    return out
}

// Outcome per candidate fullName after the rerun:
//   confirmed   - a newer result exists and the newest one is failed/broken
//   flaky       - newer results exist and the newest one is not failed/broken
//   unconfirmed - no newer result (the rerun did not execute it)
// A fullName with several invocations is confirmed if any invocation is confirmed,
// otherwise unconfirmed if any invocation was not rerun, otherwise flaky.
Map classify(List described, Map candidates) {
    def perName = [:]
    (candidates ?: [:]).each { key, entry ->
        long lastStart = (entry.lastStart ?: 0) as long
        def newest = null
        (described ?: []).each { d ->
            long start = (d?.start ?: 0) as long
            if (identity(d as Map) == key.toString() && start > lastStart &&
                    (newest == null || start >= ((newest.start ?: 0) as long))) {
                newest = d
            }
        }
        def verdict = newest == null ? 'unconfirmed' :
            (newest.status in ['failed', 'broken'] ? 'confirmed' : 'flaky')
        def fn = entry.fullName.toString()
        def prev = perName[fn]
        if (prev == null || verdict == 'confirmed' || (verdict == 'unconfirmed' && prev == 'flaky')) {
            perName[fn] = verdict
        }
    }
    def pick = { String v -> perName.findAll { it.value == v }.collect { it.key } as Set }
    return [confirmed: pick('confirmed'), flaky: pick('flaky'), unconfirmed: pick('unconfirmed')]
}

String jsonViaPipelineSteps(script, String fileName, Object value) {
    script.writeJSON(file: fileName, json: value)
    return script.readFile(fileName).trim()
}

// ---------- orchestration (side-effecting) ----------

boolean enabled(script) {
    return (script.configHelper.get(script, 'integration.delta.enabled', 'true')?.toString() ?: 'true').toBoolean()
}

// Dump every allure *-result.json as one JSON array of {fullName,historyId,status,labels,start}.
// One sh + one readFile keeps CPS step count flat (vs readFile per ~2000 files).
List readResults(script) {
    script.sh(label: 'collect allure results', script: '''set +e
python3 - <<'PY'
import json, glob, os
dirs = ["tests/integration-tests/alpha-integration-tests/target/allure-results",
        "tests/integration-tests/beta-integration-tests/target/allure-results"]
out = []
for d in dirs:
    for f in glob.glob(os.path.join(d, "*-result.json")):
        try:
            r = json.load(open(f))
        except Exception:
            continue
        out.append({"fullName": r.get("fullName") or r.get("name"),
                    "historyId": r.get("historyId"),
                    "status": r.get("status"),
                    "labels": r.get("labels", []),
                    "start": r.get("start", 0)})
json.dump(out, open(".allure-described.json", "w"))
PY''')
    if (!script.fileExists('.allure-described.json')) {
        script.echo 'Integration delta: no allure results collected.'
        return []
    }
    return new JsonSlurperClassic().parseText(script.readFile('.allure-described.json')) as List
}

// Baseline failed/broken fullNames from the reference test_results report (chronic red).
// Missing baseline => empty set (every current failure counts as new — fail loud, not silent).
Set baselineFailed(script) {
    try {
        script.copyArtifacts(
            projectName: "${script.params.TEST_RESULTS_PREFIX}/${script.env.TESTS_VERSION_PATTERN}",
            selector: script.lastSuccessful(),
            filter: 'allure-report.zip',
            target: '.delta-baseline',
            flatten: true)
    } catch (Exception e) {
        script.echo "Integration delta: baseline '${script.params.TEST_RESULTS_PREFIX}/${script.env.TESTS_VERSION_PATTERN}' unavailable (${e.message}); baseline treated as empty."
        return [] as Set
    }
    script.sh(label: 'baseline failed set', script: '''set +e
cd .delta-baseline && unzip -oq allure-report.zip
python3 - <<'PY'
import json, glob
out = set()
for f in glob.glob("**/data/test-cases/*.json", recursive=True):
    try:
        d = json.load(open(f))
    except Exception:
        continue
    fn = d.get("fullName") or d.get("name")
    if fn and d.get("status") in ("failed", "broken"):
        out.add(fn)
json.dump(sorted(out), open("baseline-failed.json", "w"))
PY''')
    if (!script.fileExists('.delta-baseline/baseline-failed.json')) {
        return [] as Set
    }
    return (new JsonSlurperClassic().parseText(script.readFile('.delta-baseline/baseline-failed.json')) as List) as Set
}

// Step 1 — runs after 'Run tests', before retryFlakyTests: write the candidates to rerun.
def writeRetryable(script) {
    if (!enabled(script)) {
        script.echo 'Integration delta: integration.delta.enabled=false; skipping.'
        return
    }
    def described = readResults(script)
    Set currentFailed = failedSet(described)
    Set baseFailed = baselineFailed(script)
    Set regressions = newRegressions(currentFailed, baseFailed)
    def filters = mavenFilters(described, regressions)
    script.writeFile file: 'retryable-failures.txt', text: filters.join('\n')
    jsonViaPipelineSteps(script, '.delta-candidates.json', candidateIndex(described, regressions))
    script.env.DELTA_CANDIDATES = regressions.size().toString()
    script.echo "Integration delta: current failed=${currentFailed.size()}, baseline failed/broken=${baseFailed.size()}, NEW=${regressions.size()} -> ${filters.size()} test method(s) queued for rerun confirmation."
    if (filters.size() < regressions.size()) {
        script.echo "Integration delta: ${regressions.size() - filters.size()} candidate(s) have no rerunnable Class#method and will stay unconfirmed."
    }
}

// Step 2 — runs after retryFlakyTests: confirm which candidates are still failing.
def confirm(script) {
    if (!enabled(script)) {
        return
    }
    def candidates = [:]
    if (script.fileExists('.delta-candidates.json')) {
        candidates = new JsonSlurperClassic().parseText(script.readFile('.delta-candidates.json')) as Map
    }
    if (!candidates) {
        script.env.CONFIRMED_REGRESSIONS = '0'
        script.env.UNCONFIRMED_REGRESSIONS = '0'
        script.echo 'Integration delta: no candidates; CONFIRMED_REGRESSIONS=0.'
        return
    }
    def outcome = classify(readResults(script), candidates)
    def conf = (outcome.confirmed as List).sort()
    def unconf = (outcome.unconfirmed as List).sort()
    script.env.CONFIRMED_REGRESSIONS = conf.size().toString()
    script.env.UNCONFIRMED_REGRESSIONS = unconf.size().toString()
    script.writeFile file: 'confirmed-regressions.txt', text: conf.join('\n')
    script.writeFile file: 'unconfirmed-regressions.txt', text: unconf.join('\n')
    script.archiveArtifacts artifacts: 'confirmed-regressions.txt, unconfirmed-regressions.txt', allowEmptyArchive: true
    script.echo "Integration delta: CONFIRMED_REGRESSIONS=${conf.size()}, flaky=${(outcome.flaky as List).size()}, UNCONFIRMED (not rerun)=${unconf.size()}."
    if (conf) {
        script.echo "Integration delta: confirmed -> ${conf.join(', ')}"
    }
    if (unconf) {
        script.unstable("Integration delta: ${unconf.size()} candidate(s) were not rerun; they are NOT counted as confirmed regressions.")
    }
}

return this
