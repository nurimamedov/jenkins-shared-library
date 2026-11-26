import spock.lang.Specification

class MattermostHelperSpec extends Specification {
    def h = new mattermostHelper()

    def "compact test report includes dashboard only when URL is present"() {
        given:
        def base = [
            icon: '✅', testLabel: 'Smoke tests', label: 'УСПЕХ', duration: '1 min',
            alphaVersion: '1.14', betaVersion: '1.14', testBranch: 'release/1.14',
            reportUrl: 'https://jenkins/allure', buildLink: 'https://jenkins/1'
        ]

        expect:
        h.compactTestReportLines(base).size() == 3
        h.compactTestReportLines(base + [dashboardRunUrl: '  ']).size() == 3
        h.compactTestReportLines(base + [dashboardRunUrl: 'https://registry/#/tests?run=job%231']).last() ==
            'Dashboard: https://registry/#/tests?run=job%231'
    }

    def "suppresses only an identical-status repeat for the same dedupeKey"() {
        given:
        def cache = h._withRecorded([:], 'mr-1182-CheckMR', 'FAILURE')

        expect:
        h._shouldSuppress(cache, 'mr-1182-CheckMR', 'FAILURE')    // same key+status -> suppress (no dup)
        !h._shouldSuppress(cache, 'mr-1182-CheckMR', 'SUCCESS')   // status changed -> send
        !h._shouldSuppress(cache, 'mr-9999-CheckMR', 'FAILURE')   // different key -> send
        !h._shouldSuppress([:], 'mr-1182-CheckMR', 'FAILURE')     // empty cache -> send
        !h._shouldSuppress(cache, null, 'FAILURE')                // no dedupeKey -> never suppress
    }

    def "withRecorded stores status and a timestamp"() {
        when:
        def cache = h._withRecorded([:], 'k', 'SUCCESS')
        then:
        cache['k'].status == 'SUCCESS'
        cache['k'].timestamp instanceof Long
    }

    def "bumpFailure increments a consecutive-failure counter"() {
        given:
        def counts = [:]
        expect:
        h.bumpFailure(counts, '1182') == 1
        h.bumpFailure(counts, '1182') == 2
        h.bumpFailure(counts, '1182') == 3
        h.bumpFailure(counts, '9999') == 1
        h.bumpFailure(counts, null) == 0
    }

    def "clearFailure resets a counter (called on success)"() {
        given:
        def counts = ['1182': 3]
        expect:
        h.clearFailure(counts, '1182') == [:]
    }

    // ---- rate limit (<=5/min) ----

    def "applyRateLimit allows up to max sends in the window, then blocks"() {
        given: "4 sends already in the last minute, max 5/min"
        def now = 1_000_000L
        def prior = [now - 5000, now - 4000, now - 3000, now - 1000]

        when: "the 5th send"
        def d5 = h.applyRateLimit(prior, now, 5, 60000L)
        then: "allowed and recorded"
        d5.allowed
        d5.timestamps.size() == 5

        when: "a 6th send in the same window"
        def d6 = h.applyRateLimit(d5.timestamps, now + 100, 5, 60000L)
        then: "blocked, list not grown"
        !d6.allowed
        d6.timestamps.size() == 5
    }

    def "applyRateLimit prunes entries older than the window so sending resumes"() {
        given: "5 sends, all older than 60s"
        def now = 1_000_000L
        def prior = (1..5).collect { now - 60000 - (it * 1000) }

        when:
        def d = h.applyRateLimit(prior, now, 5, 60000L)

        then: "stale entries pruned, send allowed"
        d.allowed
        d.timestamps == [now]
    }

    def "applyRateLimit tolerates null/empty history"() {
        expect:
        h.applyRateLimit(null, 1000L, 5, 60000L) == [allowed: true, timestamps: [1000L]]
    }

    def "channel handle matches the Mattermost URL name, not the display name"() {
        expect:
        h.channelHandle('ci-alerts') == 'ci-alerts'
        h.channelHandle('ci-alerts') == 'ci-alerts'
        h.channelHandle(' QA-alerts ') == 'qa-alerts'
        h.channelHandle('~qa-alerts') == 'qa-alerts'
        h.channelHandle('@ci.owner') == '@ci.owner'
        h.channelHandle('__webhook_default__') == '__webhook_default__'
        h.channelHandle(null) == ''
    }

    def "parameterized cron counts as a scheduled run"() {
        expect:
        h.hasTimerCause([[_class: 'org.jenkinsci.plugins.parameterizedscheduler.ParameterizedTimerTriggerCause',
                          shortDescription: 'Started by timer with parameters: {period=daily}']])
        h.hasTimerCause([[_class: 'hudson.triggers.TimerTrigger$TimerTriggerCause']])
        !h.hasTimerCause([[_class: 'hudson.model.Cause$UserIdCause', userId: 'ci-owner']])
        !h.hasTimerCause([[_class: 'org.jenkinsci.plugins.workflow.support.steps.build.BuildUpstreamCause']])
        !h.hasTimerCause(null)
    }

    def "webhook id in a Mattermost error body is redacted"() {
        expect:
        h.redactWebhookId('{"message":"Failed to handle the payload of media type application/json for incoming webhook abcdefghijklmnopqrstuvwxyz."}') ==
            '{"message":"Failed to handle the payload of media type application/json for incoming webhook <redacted>."}'
        h.redactWebhookId(null) == ''
    }
}
