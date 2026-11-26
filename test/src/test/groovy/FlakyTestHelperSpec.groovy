import spock.lang.Specification

class FlakyTestHelperSpec extends Specification {
    def h = new flakyTestHelper()

    def "a fail with a same-commit pass in history is flaky"() {
        expect:
        h.isFlaky('failed', 'abc', [[commit: 'abc', status: 'passed']])
    }
    def "a fail with no same-commit pass is not flaky"() {
        expect:
        !h.isFlaky('failed', 'abc', [[commit: 'xyz', status: 'passed'], [commit: 'abc', status: 'failed']])
    }
    def "a passing test is never flaky"() {
        expect:
        !h.isFlaky('passed', 'abc', [[commit: 'abc', status: 'passed']])
    }
    def "no commit -> not flaky"() {
        expect:
        !h.isFlaky('failed', null, [[commit: 'abc', status: 'passed']])
    }
    def "withFlaky records ids against the commit"() {
        when:
        def m = h.withFlaky([:], ['t1', 't2'], 'abc')
        then:
        m['t1'].commit == 'abc'
        m.size() == 2
    }

    def "flakyAnnotationsPayload mirrors ci metrics store to registry contract"() {
        when:
        def payload = h.flakyAnnotationsPayload(
            [
                'suite.LoginTest.shouldLogin': [commit: 'abc123', timestamp: 1713268800000L],
                '   ': [commit: 'ignored']
            ],
            [sourceUrl: 'https://jenkins.example/job/1/']
        )

        then:
        payload.items.size() == 1
        payload.items[0].historyKey == 'suite.LoginTest.shouldLogin'
        payload.items[0].source == 'alpha-ci'
        payload.items[0].severity == 'warn'
        payload.items[0].updatedAtUtc == '2024-04-16T12:00:00Z'
        payload.items[0].reason == 'Detected flaky on commit abc123'
        payload.items[0].sourceUrl == 'https://jenkins.example/job/1/'
    }
}
