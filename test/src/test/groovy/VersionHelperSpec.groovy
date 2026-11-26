import spock.lang.Specification

class VersionHelperSpec extends Specification {

    def "captureBuiltCommit returns ALPHA registry payload from checkout git metadata"() {
        given:
        def helper = loadHelper()
        def script = new VersionScriptDouble()

        when:
        def payload = helper.captureBuiltCommit(script, 'alpha_core', [
            checkoutDir: 'alpha-core',
            branch: 'develop/1.13.0',
            imageDigest: 'sha256:alpha'
        ])

        then:
        payload == [
            alphaBranch         : 'develop/1.13.0',
            alphaCommit         : '0123456789abcdef0123456789abcdef01234567',
            alphaCommitAt       : '2026-06-21T10:15:00+03:00',
            alphaBuiltMergeCount: 7,
            alphaImageDigest    : 'sha256:alpha'
        ]
        script.commands.every { !it.toLowerCase().contains('token') && !it.toLowerCase().contains('authorization') }
        script.commands.any { it.contains("cd 'alpha-core'") }
        script.commands.any { it.contains('git rev-parse HEAD') }
        script.commands.any { it.contains('git log -1 --format=%cI') }
        script.commands.any { it.contains('git rev-list --merges --count') }
    }

    def "captureBuiltCommit returns COMMON pin branch and explicit metadata without git calls"() {
        given:
        def helper = loadHelper()
        def script = new VersionScriptDouble()

        when:
        def payload = helper.captureBuiltCommit(script, 'common', [
            branch: 'release/1.10',
            commit: 'abcdefabcdefabcdefabcdefabcdefabcdefabcd',
            commitAtUtc: '2026-06-21T07:00:00Z',
            builtMergeCount: 3,
            commonPinBranch: 'stable/common-1.10'
        ])

        then:
        payload == [
            commonBranch         : 'release/1.10',
            commonCommit         : 'abcdefabcdefabcdefabcdefabcdefabcdefabcd',
            commonCommitAt       : '2026-06-21T07:00:00Z',
            commonBuiltMergeCount: 3,
            commonPinBranch      : 'stable/common-1.10'
        ]
        script.commands.isEmpty()
    }

    def "captureBuiltCommit is best effort by default and can hard fail for tests"() {
        given:
        def helper = loadHelper()
        def script = new VersionScriptDouble(failGit: true)

        expect:
        helper.captureBuiltCommit(script, 'alpha_core') == [:]
        script.messages.last().contains('WARNING: could not capture alpha_core built commit metadata')

        when:
        helper.captureBuiltCommit(script, 'unknown_repo', [failOnError: true])

        then:
        thrown(IllegalStateException)
    }

    private static Script loadHelper() {
        def candidates = [
            new File('../vars/versionHelper.groovy'),
            new File('vars/versionHelper.groovy')
        ].collect { it.canonicalFile }
        def helperFile = candidates.find { it.isFile() }
        assert helperFile != null
        return new GroovyShell().parse(helperFile)
    }

    private static class VersionScriptDouble {
        boolean failGit
        List<String> commands = []
        List<String> messages = []
        def env = [
            GIT_COMMIT: 'fedcba9876543210fedcba9876543210fedcba98',
            BRANCH_NAME: 'develop/1.13.0'
        ]

        VersionScriptDouble(Map args = [:]) {
            failGit = args.failGit ?: false
        }

        void echo(String message) {
            messages << message
        }

        void error(String message) {
            throw new IllegalStateException(message)
        }

        Object sh(Map args) {
            commands << args.script
            if (failGit) {
                throw new RuntimeException('git failed')
            }
            if (args.script.contains('git rev-parse HEAD')) {
                return '0123456789abcdef0123456789abcdef01234567\n'
            }
            if (args.script.contains('git log -1 --format=%cI')) {
                return '2026-06-21T10:15:00+03:00\n'
            }
            if (args.script.contains('git rev-list --merges --count')) {
                return '7\n'
            }
            if (args.script.contains('git rev-parse --abbrev-ref HEAD')) {
                return 'develop/1.13.0\n'
            }
            return ''
        }
    }
}
