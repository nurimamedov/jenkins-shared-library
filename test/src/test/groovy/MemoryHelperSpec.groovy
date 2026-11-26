import spock.lang.Specification

class MemoryHelperSpec extends Specification {
    def helper = new memoryHelper()

    def "derives heap from total memory (half, quartered Xms)"() {
        given:
        def script = [ sh: { Map m -> "8192" }, echo: { String s -> } ]
        when:
        def opts = helper.calculateMavenOpts(script)
        then:
        opts.contains("-Xmx4096m")
        opts.contains("-Xms1024m")
        opts.contains("ReservedCodeCacheSize=1024m")
    }

    def "caps heap at the max"() {
        given:
        def script = [ sh: { Map m -> "65536" }, echo: { String s -> } ]
        expect:
        helper.calculateMavenOpts(script).contains("-Xmx16384m")
    }

    def "falls back to 4096MB default when memory cannot be read"() {
        given:
        def script = [ sh: { Map m -> throw new RuntimeException("no free") }, echo: { String s -> } ]
        expect:
        helper.calculateMavenOpts(script).contains("-Xmx2048m")
    }

    // ---- repo isolation ----

    def "buildRepoIsolationOpts is empty unless enabled and a tail is set"() {
        expect:
        helper.buildRepoIsolationOpts(false, '/opt/m2-warm', '3', '42') == ''
        helper.buildRepoIsolationOpts(true, '', '3', '42') == ''
        helper.buildRepoIsolationOpts(true, '   ', '3', '42') == ''
    }

    def "buildRepoIsolationOpts builds a per-build head + read-only tail"() {
        expect:
        helper.buildRepoIsolationOpts(true, '/opt/m2-warm', '3', '42') ==
            '-Dmaven.repo.local.head=/tmp/m2-3-42 -Dmaven.repo.local.tail=/opt/m2-warm'
    }

    def "buildRepoIsolationOpts defaults missing executor/build to 0 (manual/priming runs)"() {
        expect:
        helper.buildRepoIsolationOpts(true, '/opt/m2-warm', null, null) ==
            '-Dmaven.repo.local.head=/tmp/m2-0-0 -Dmaven.repo.local.tail=/opt/m2-warm'
    }

    def "resolveRepoTail defaults to the agent's own ~/.m2 when no explicit tail (no infra needed)"() {
        expect:
        helper.resolveRepoTail('', '/root') == '/root/.m2/repository'
        helper.resolveRepoTail('   ', '/home/jenkins') == '/home/jenkins/.m2/repository'
        helper.resolveRepoTail(null, null) == '/root/.m2/repository'
    }

    def "resolveRepoTail honours an explicit configured tail"() {
        expect:
        helper.resolveRepoTail('/opt/m2-warm/repository', '/root') == '/opt/m2-warm/repository'
    }
}
