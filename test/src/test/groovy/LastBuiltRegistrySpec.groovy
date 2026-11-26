import spock.lang.Specification

class LastBuiltRegistrySpec extends Specification {
    def reg = new lastBuiltRegistry()
    long now = 1_000_000_000_000L
    Map entry(String c, long ageH) { [commit: c, buildNumber: 7, timestamp: now - (long)(ageH * 3600000L)] }

    def "reuses a recent build of the same commit"() {
        expect:
        reg.shouldReuse(entry('abc', 2), 'abc', 24, now)
    }
    def "does not reuse a different commit"() {
        expect:
        !reg.shouldReuse(entry('abc', 2), 'xyz', 24, now)
    }
    def "does not reuse a build older than maxAgeHours"() {
        expect:
        !reg.shouldReuse(entry('abc', 30), 'abc', 24, now)
    }
    def "does not reuse when there is no registry entry"() {
        expect:
        !reg.shouldReuse(null, 'abc', 24, now)
        !reg.shouldReuse([:], 'abc', 24, now)
    }
    def "does not reuse with missing commit or timestamp"() {
        expect:
        !reg.shouldReuse(entry('abc', 2), null, 24, now)
        !reg.shouldReuse([commit: 'abc', timestamp: 0L], 'abc', 24, now)
    }

    def "lock variable key is GitLab-variable safe and bounded"() {
        expect:
        reg.lockVariableKey('alpha-prod', 'develop/1.13.0') == 'LASTBUILT_ALPHA_PROD_DEVELOP_1_13_0'
        reg.lockVariableKey('x' * 300, 'branch').size() == 240
    }

    def "buildOrReuse slot is the downstream job leaf name"() {
        expect:
        reg.jobKind('ALPHA/publishToArtifactory/Build_Full') == 'Build_Full'
        reg.jobKind('BETA/Build_Full') == 'Build_Full'
        reg.jobKind('ALPHA/build_for_push_and_merge_request') == 'build_for_push_and_merge_request'
        reg.jobKind('') == 'downstream'
        reg.jobKind(null) == 'downstream'
    }

    def "smart-build baseline keeps its file, reuse slots get their own"() {
        expect:
        reg.registryFileName('alpha', 'develop/1.18.x', '') == 'alpha-develop-1.18.x.json'
        reg.registryFileName('alpha', 'develop/1.18.x', null) == 'alpha-develop-1.18.x.json'
        reg.registryFileName('alpha', 'develop/1.18.x', 'Build_Full') == 'alpha-develop-1.18.x-Build_Full.json'
        reg.registryFileName('beta', null, 'Build_Full') == 'beta-unknown-Build_Full.json'
    }

    def "a reuse slot never collides with the baseline file of the same branch"() {
        expect:
        reg.registryFileName('alpha', 'develop/1.18.x', reg.jobKind(job)) != reg.registryFileName('alpha', 'develop/1.18.x', '')

        where:
        job << ['ALPHA/publishToArtifactory/Build_Full', 'ALPHA/build_for_push_and_merge_request', '', null]
    }

    def "only SUCCESS is recorded for reuse"() {
        expect:
        reg.shouldRecord(result) == recorded

        where:
        result     || recorded
        'SUCCESS'  || true
        'UNSTABLE' || false
        'FAILURE'  || false
        'ABORTED'  || false
        null       || false
    }
}
