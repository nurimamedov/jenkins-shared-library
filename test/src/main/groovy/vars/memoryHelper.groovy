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

/** Pure: split-local-repo args (writable /tmp head + read-only warm tail). '' unless enabled+tail. */
static String buildRepoIsolationOpts(boolean enabled, String tail, String executor, String buildNumber) {
    if (!enabled || !tail?.trim()) { return '' }
    def head = "/tmp/m2-${(executor ?: '0').trim()}-${(buildNumber ?: '0').trim()}"
    return "-Dmaven.repo.local.head=${head} -Dmaven.repo.local.tail=${tail.trim()}"
}

/** Pure: effective warm tail — explicit config wins, else the agent's own ~/.m2/repository (read-only). */
static String resolveRepoTail(String configTail, String home) {
    if (configTail?.trim()) { return configTail.trim() }
    def h = (home?.trim()) ?: '/root'
    return "${h}/.m2/repository"
}
