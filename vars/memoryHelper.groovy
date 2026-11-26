def calculateMavenOpts(script, int maxHeapMb = 16384, double heapFraction = 0.5) {
    def totalMb
    try {
        def raw = script.sh(returnStdout: true, script: """
            if [ -r /proc/meminfo ]; then
                awk '/^MemTotal:/ {print int(\$2/1024)}' /proc/meminfo
            elif command -v free >/dev/null; then
                free -m | awk '/^Mem:/ {print \$2}'
            else
                echo 4096
            fi
        """).trim()
        totalMb = raw.isInteger() ? raw.toInteger() : 4096
    } catch (Exception e) {
        script.echo "WARN: could not read memory, defaulting to 4096MB. ${e.message}"
        totalMb = 4096
    }
    def heap = Math.min((totalMb * heapFraction).toInteger(), maxHeapMb)
    def initial = (heap / 4).toInteger()
    return "-Xmx${heap}m -Xms${initial}m -XX:ReservedCodeCacheSize=1024m -Daether.syncContext.named.factory=rwlock-local"
}

/**
 * Pure (unit-tested): the split-local-repo args that give each build a private,
 * ephemeral writable HEAD under /tmp plus a READ-ONLY warm TAIL, so concurrent Maven
 * processes can't corrupt a shared local repo (which is why the MR build was pinned -T1).
 * Returns '' unless enabled AND a tail is given. Requires Maven 3.9.10+.
 */
static String buildRepoIsolationOpts(boolean enabled, String tail, String executor, String buildNumber) {
    if (!enabled || !tail?.trim()) { return '' }
    def head = "/tmp/m2-${(executor ?: '0').trim()}-${(buildNumber ?: '0').trim()}"
    return "-Dmaven.repo.local.head=${head} -Dmaven.repo.local.tail=${tail.trim()}"
}

/**
 * Pure (unit-tested): the effective warm tail. An explicit maven.repo.local.tail wins;
 * otherwise default to the agent's existing persistent ~/.m2/repository, which the split
 * repo serves READ-ONLY — so no new infra is needed (the warm cache already exists on the
 * agent; only writes are redirected to the private /tmp head).
 */
static String resolveRepoTail(String configTail, String home) {
    if (configTail?.trim()) { return configTail.trim() }
    def h = (home?.trim()) ?: '/root'
    return "${h}/.m2/repository"
}

/**
 * Resolve the repo-isolation args from config + the live build env. When enabled,
 * the warm tail defaults to the
 * agent's own ~/.m2/repository (no infra), unless maven.repo.local.tail overrides it.
 * Append the result to MAVEN_OPTS.
 */
def mavenRepoIsolationOpts(script) {
    def enabled = (script.configHelper.get(script, 'maven.repo_isolation.enabled', 'false')).toString().trim().toBoolean()
    if (!enabled) { return '' }
    def configTail = (script.configHelper.get(script, 'maven.repo.local.tail', '') ?: '').toString()
    def home = ''
    try { home = script.sh(returnStdout: true, script: 'printf %s "$HOME"').trim() } catch (Exception ignored) { }
    def tail = resolveRepoTail(configTail, home)
    return buildRepoIsolationOpts(enabled, tail, script.env.EXECUTOR_NUMBER, script.env.BUILD_NUMBER)
}
