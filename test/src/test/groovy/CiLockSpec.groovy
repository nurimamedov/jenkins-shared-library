import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Specification

class CiLockSpec extends Specification {

    static final String MISSING_LOCK = "No such DSL method 'lock' found among steps [echo, sh]"

    def helper = new GroovyShell().parse(new File('../vars/ciLock.groovy'))
    Map gitlab = [:]
    List requests = []
    List echoes = []
    List sleeps = []
    Closure onSleep = {}

    // GitLab project-variable API: create fails once the key exists, which is the lock.
    Map httpRequest(Map args) {
        requests << "${args.httpMode} ${args.url}".toString()
        def key = args.url.tokenize('/').last()
        switch (args.httpMode) {
            case 'POST':
                def payload = new JsonSlurper().parseText(args.requestBody)
                if (gitlab.containsKey(payload.key)) {
                    return [status: 400, content: JsonOutput.toJson([message: [key: ["${payload.key} has already been taken".toString()]]])]
                }
                gitlab[payload.key] = payload.value
                return [status: 201, content: JsonOutput.toJson(payload)]
            case 'GET':
                return gitlab.containsKey(key) ? [status: 200, content: JsonOutput.toJson([key: key, value: gitlab[key]])] :
                    [status: 404, content: '{"message":"404 Variable Not Found"}']
            case 'DELETE':
                return gitlab.remove(key) != null ? [status: 204, content: ''] : [status: 404, content: '']
        }
        throw new IllegalArgumentException(args.httpMode as String)
    }

    Map steps(Map extra = [:]) {
        return [
            env            : [JOB_NAME: 'ALPHA/Smoke_Tests', BUILD_NUMBER: '360', BUILD_URL: 'https://jenkins/job/ALPHA/job/Smoke_Tests/360/'],
            error          : { message -> throw new IllegalStateException(message.toString()) },
            echo           : { message -> echoes << message.toString() },
            sleep          : { Map args -> sleeps << args.time; onSleep.call() },
            withCredentials: { List bindings, Closure body -> body.call() },
            string         : { Map args -> args },
            configHelper   : [get: { script, String key, String defaultValue -> defaultValue }],
            httpRequest    : { Map args -> httpRequest(args) }
        ] + extra
    }

    static Map missingLockStep() {
        return [lock: { Map args, Closure body -> throw new NoSuchMethodError(MISSING_LOCK) }]
    }

    static String holder(Map fields) {
        return JsonOutput.toJson([resource: 'r', job: 'other', build: '1', buildUrl: 'https://jenkins/other/1/',
                                  timestamp: System.currentTimeMillis(), token: 'other-token'] + fields)
    }

    def "uses the lock step when lockable-resources is installed"() {
        given:
        def locked = []
        def script = steps(lock: { Map args, Closure body -> locked << args.resource; body.call() })
        int runs = 0

        when:
        def result = helper.withLock(script, [resource: 'shared-vm-lifetime-srv8-a.beta.cloud.example.com']) { runs++; 'done' }

        then:
        result == 'done'
        runs == 1
        locked == ['shared-vm-lifetime-srv8-a.beta.cloud.example.com']
        requests.isEmpty()
    }

    def "falls back to a GitLab variable lock when the lock step is missing and releases it"() {
        given:
        def key = 'CI_LOCK_SHARED_VM_LIFETIME_SRV8_A_BETA_CLOUD_EXAMPLE_COM'
        def seenDuringBody = null
        int runs = 0

        when:
        def result = helper.withLock(steps(missingLockStep()), [resource: 'shared-vm-lifetime-srv8-a.beta.cloud.example.com']) {
            runs++
            seenDuringBody = new JsonSlurper().parseText(gitlab[key])
            'renewed'
        }

        then:
        result == 'renewed'
        runs == 1
        seenDuringBody.buildUrl == 'https://jenkins/job/ALPHA/job/Smoke_Tests/360/'
        seenDuringBody.resource == 'shared-vm-lifetime-srv8-a.beta.cloud.example.com'
        gitlab.isEmpty()
        requests.first() == 'POST https://gitlab.example.com/api/v4/projects/1001/variables'
        requests.last() == "DELETE https://gitlab.example.com/api/v4/projects/1001/variables/${key}".toString()
        echoes.any { it.contains('lockable-resources is not installed') }
    }

    def "a Groovy-level missing lock method also selects the fallback"() {
        when:
        def result = helper.withLock(steps(), [resource: 'x']) { 'ok' }

        then:
        result == 'ok'
        gitlab.isEmpty()
        requests.count { it.startsWith('POST') } == 1
    }

    def "a failure raised inside the body is rethrown and the body is never re-run"() {
        given:
        int runs = 0
        def script = steps(lock: { Map args, Closure body -> body.call() })

        when:
        helper.withLock(script, [resource: 'x']) {
            runs++
            throw new NoSuchMethodError(MISSING_LOCK)
        }

        then:
        thrown(NoSuchMethodError)
        runs == 1
        requests.isEmpty()
    }

    def "the GitLab lease is released when the body fails"() {
        when:
        helper.withLock(steps(missingLockStep()), [resource: 'x']) { throw new IllegalStateException('renewal failed') }

        then:
        def e = thrown(IllegalStateException)
        e.message == 'renewal failed'
        gitlab.isEmpty()
    }

    def "waits for a live holder and acquires after it releases"() {
        given:
        gitlab['CI_LOCK_X'] = holder([:])
        onSleep = { gitlab.remove('CI_LOCK_X') }
        int runs = 0

        when:
        helper.withLock(steps(missingLockStep()), [resource: 'x', pollSeconds: 7]) { runs++ }

        then:
        runs == 1
        sleeps == [7]
        echoes.any { it.contains('held by https://jenkins/other/1/') }
        gitlab.isEmpty()
    }

    def "breaks a stale lease left by a dead build"() {
        given:
        gitlab['CI_LOCK_X'] = holder([timestamp: System.currentTimeMillis() - 3 * 3600_000L])
        int runs = 0

        when:
        helper.withLock(steps(missingLockStep()), [resource: 'x', staleMinutes: 60]) { runs++ }

        then:
        runs == 1
        sleeps.isEmpty()
        echoes.any { it.contains('breaking stale lease') }
        gitlab.isEmpty()
    }

    def "times out with the holder named and never runs the body"() {
        given:
        gitlab['CI_LOCK_X'] = holder([:])
        int runs = 0

        when:
        helper.withLock(steps(missingLockStep()), [resource: 'x', waitSeconds: 0]) { runs++ }

        then:
        def e = thrown(IllegalStateException)
        e.message.contains('timed out')
        e.message.contains('https://jenkins/other/1/')
        runs == 0
        gitlab['CI_LOCK_X'] != null
    }

    def "does not delete a lease that another build took over"() {
        given:
        def takeover = holder([:])

        when:
        helper.withLock(steps(missingLockStep()), [resource: 'x']) { gitlab['CI_LOCK_X'] = takeover }

        then:
        gitlab['CI_LOCK_X'] == takeover
        !requests.any { it.startsWith('DELETE') }
        echoes.any { it.contains('leaving it in place') }
    }

    def "fails fast when GitLab rejects the token instead of waiting out the timeout"() {
        given:
        def script = steps(missingLockStep() + [httpRequest: { Map args -> [status: 403, content: '{"message":"403 Forbidden"}'] }])
        int runs = 0

        when:
        helper.withLock(script, [resource: 'x']) { runs++ }

        then:
        def e = thrown(IllegalStateException)
        e.message.contains('HTTP 403')
        runs == 0
    }

    def "gitlab backend skips the lock step entirely"() {
        given:
        def script = steps(lock: { Map args, Closure body -> throw new AssertionError('lock step must not be used') })

        when:
        def result = helper.withLock(script, [resource: 'x', backend: 'gitlab']) { 'ok' }

        then:
        result == 'ok'
        requests.count { it.startsWith('POST') } == 1
    }

    def "explicit project, credential and variable key override the defaults"() {
        given:
        def credentials = []
        def script = steps(missingLockStep() + [string: { Map args -> credentials << args.credentialsId; args }])

        when:
        helper.withLock(script, [resource: 'lastbuilt-beta-develop/1.18.x', variableKey: 'LASTBUILT_BETA_DEVELOP_1_18_X',
                                 projectId: '1002', credentialId: 'gitlab_beta_tech_user_access_token_rev']) { 'ok' }

        then:
        requests.first() == 'POST https://gitlab.example.com/api/v4/projects/1002/variables'
        requests.last() == 'DELETE https://gitlab.example.com/api/v4/projects/1002/variables/LASTBUILT_BETA_DEVELOP_1_18_X'
        credentials.toSet() == ['gitlab_beta_tech_user_access_token_rev'] as Set
    }

    def "variable keys are GitLab-safe and bounded"() {
        expect:
        helper.variableKey('shared-vm-lifetime-srv8-a.beta.cloud.example.com') ==
            'CI_LOCK_SHARED_VM_LIFETIME_SRV8_A_BETA_CLOUD_EXAMPLE_COM'
        helper.variableKey('x' * 300).size() == 240
    }

    def "stale decision uses the lease timestamp"() {
        given:
        long now = 1_000_000_000_000L

        expect:
        !helper.isStaleLock([timestamp: now - 5 * 60000L], now, 30)
        helper.isStaleLock([timestamp: now - 31 * 60000L], now, 30)
        !helper.isStaleLock([:], now, 30)
    }

    def "split acquire and release hold the GitLab lease between pipeline stages"() {
        given:
        def script = steps(lock: { Map args, Closure body -> throw new AssertionError('split form never uses lock') })

        when:
        def lease = helper.acquire(script, [resource: 'smoke-stand-daily-4x'])

        then:
        lease.key == 'CI_LOCK_SMOKE_STAND_DAILY_4X'
        new JsonSlurper().parseText(gitlab[lease.key]).token == lease.token

        when:
        helper.release(script, lease)
        helper.release(script, lease)

        then:
        gitlab.isEmpty()
        requests.count { it.startsWith('DELETE') } == 1
    }

    def "a second run of the same stand waits for the first one's lease"() {
        given:
        def script = steps()
        def first = helper.acquire(script, [resource: 'smoke-stand-daily-4x'])
        onSleep = { helper.release(script, first) }

        when:
        def second = helper.acquire(script, [resource: 'smoke-stand-daily-4x', pollSeconds: 60])

        then:
        sleeps == [60]
        second.token != first.token
        new JsonSlurper().parseText(gitlab[second.key]).token == second.token
    }

    def "different stands do not block each other"() {
        given:
        def script = steps()

        when:
        def a = helper.acquire(script, [resource: 'smoke-stand-daily-4x'])
        def b = helper.acquire(script, [resource: 'smoke-stand-daily-7x'])

        then:
        sleeps.isEmpty()
        gitlab.keySet() == [a.key, b.key] as Set
    }

    def "release tolerates a lease that was never acquired"() {
        when:
        helper.release(steps(), null)
        helper.release(steps(), [:])

        then:
        requests.isEmpty()
    }
}
