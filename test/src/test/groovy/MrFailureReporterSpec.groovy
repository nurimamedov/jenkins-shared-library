import spock.lang.Specification

/** Pure-logic tests for mrFailureReporter on fixture logs. */
class MrFailureReporterSpec extends Specification {

    def r = new mrFailureReporter()

    def "classifyFailingModule prefers the failed-goal project"() {
        given:
        def log = '''[INFO] Building beta-cos-service 1.13.0
[INFO] Building beta-pss-service 1.13.0
[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:compile (default) on project beta-pss-service: Compilation failure'''
        expect:
        r.classifyFailingModule(log) == 'beta-pss-service'
    }

    def "classifyFailingModule falls back to the last Building line before the first error"() {
        given:
        def log = '''[INFO] Building alpha-sales 1.13.0
[INFO] Building alpha-billing 1.13.0
[ERROR] some compile noise'''
        expect:
        r.classifyFailingModule(log) == 'alpha-billing'
    }

    def "parseCompileErrors handles Kotlin paren, Kotlin bracket and javac with de-dup"() {
        given:
        def log = '''[ERROR] /src/Foo.kt: (12, 5): unresolved reference: bar
[ERROR] /src/Foo.kt: (12, 5): unresolved reference: bar
[ERROR] /src/Qux.kt:[21,13] No value passed for parameter 'productBlockingReasons'
[ERROR] /src/Baz.java:[7,9] cannot find symbol'''
        when:
        def e = r.parseCompileErrors(log)
        then:
        e.size() == 3
        e[0] == [file: '/src/Foo.kt', line: 12, col: 5, message: 'unresolved reference: bar']
        e[1] == [file: '/src/Qux.kt', line: 21, col: 13, message: "No value passed for parameter 'productBlockingReasons'"]
        e[2] == [file: '/src/Baz.java', line: 7, col: 9, message: 'cannot find symbol']
    }

    def "parseJUnitFailures extracts class, test, message and first product frame"() {
        given:
        def xml = '''<?xml version="1.0"?>
<testsuite name="t">
  <testcase classname="com.example.alpha.SalesTest" name="computesTotal">
    <failure message="expected 10 but was 7" type="AssertionError">java.lang.AssertionError: expected 10 but was 7
\tat org.junit.Assert.fail(Assert.java:88)
\tat com.example.alpha.Sales.total(Sales.java:42)</failure>
  </testcase>
  <testcase classname="com.example.alpha.OkTest" name="passes"/>
</testsuite>'''
        when:
        def f = r.parseJUnitFailures(xml)
        then:
        f.size() == 1
        f[0].className == 'com.example.alpha.SalesTest'
        f[0].test == 'computesTotal'
        f[0].message == 'expected 10 but was 7'
        f[0].frame == 'at com.example.alpha.Sales.total(Sales.java:42)'
    }

    def "parseBfaCause and lastErrors"() {
        expect:
        r.parseBfaCause('noise\n[BFA] Identified problems: OutOfMemoryError in test JVM\nmore') == 'OutOfMemoryError in test JVM'
        r.lastErrors("[ERROR] a\n[ERROR] b\n[ERROR] c\n[ERROR] d\n[ERROR] e\n[ERROR] f", 3) == ['[ERROR] d', '[ERROR] e', '[ERROR] f']
    }

    def "parseMavenCauses classifies infra and dependency failures"() {
        given:
        def log = '''ERROR: Could not find the Maven global settings.xml config file id:/tmp/globalSettings.xml. Make sure it exists on Managed Files
[ERROR] Failed to execute goal on project beta-pss-composites: Could not resolve dependencies for project com.example:beta:jar:1
[ERROR] \tCould not find artifact org.jetbrains.kotlin:kotlin-stdlib-common:jar:2.3.20 in maven
[ERROR] /opt/jenkins/.m2/repository/x.jar!/META-INF/x.kotlin_module: Module was compiled with an incompatible version of Kotlin. The binary version of its metadata is 2.3.0, expected version is 1.9.0.'''
        when:
        def causes = r.parseMavenCauses(log)
        then:
        causes*.type == ['ci-config', 'dependency', 'dependency', 'dependency']
        causes[0].message.contains('Could not find the Maven global settings.xml')
    }

    def "redact removes tokens, basic auth and url passwords"() {
        expect:
        r.redact('using glpat-AbC123_x-Y for clone') == 'using glpat-*** for clone'
        r.redact('Authorization: Bearer eyJhbGc.zzz') == 'Authorization: Bearer ***'
        r.redact('https://user:s3cr3t@gitlab.example.com/x.git') == 'https://user:***@gitlab.example.com/x.git'
        r.redact('password=hunter2') == 'password=***'
    }

    def "analyze prioritises compile errors over tests, then BFA, then lastErrors"() {
        given:
        def compileLog = '[INFO] Building m 1.0\n[ERROR] /A.java:[1,2] boom'
        def xml = '<testsuite><testcase classname="C" name="t"><failure message="x">at ru.x.Y(Y.java:1)</failure></testcase></testsuite>'
        expect:
        r.analyze(compileLog, [xml]).containsKey('compileErrors')         // compile wins
        r.analyze('[INFO] Building m 1.0\nnoise', [xml]).containsKey('testFailures')   // no compile → tests
        r.analyze('[ERROR] Could not find artifact g:a:jar:1 in maven', []).containsKey('mavenCauses')
        r.analyze('[BFA] x: disk full', []).bfaCause == 'disk full'        // no compile/tests/maven → BFA
        r.analyze('[ERROR] plain', []).containsKey('lastErrors')           // else lastErrors
    }

    def "render produces a compact module + cause summary and caps size"() {
        given:
        def findings = [module: 'alpha-sales', compileErrors: [[file: '/A.kt', line: 3, col: 1, message: 'bad']]]
        when:
        def out = r.render(findings)
        then:
        out.contains('alpha-sales')
        out.contains('`/A.kt:3:1` bad')

        and: "capped"
        def big = r.render([module: 'm', lastErrors: (1..2000).collect { "[ERROR] line $it" }], 500)
        big.length() <= 500
        big.endsWith('... (truncated)')
    }

    def "inlineCandidates only returns parsed lines present in the MR diff"() {
        given:
        def diff = '''@@ -209,2 +209,3 @@
 context
+brokenCall()
 next'''
        def changes = [[new_path: 'backend-services/beta-pss-composites/src/test/kotlin/SearchProductModifiersComponentTest.kt', diff: diff]]
        def index = r.buildChangedLineIndex(changes)
        def findings = [compileErrors: [[
            file: '/opt/jenkins/workspace/BETA/mr-build/backend-services/beta-pss-composites/src/test/kotlin/SearchProductModifiersComponentTest.kt',
            line: 210,
            col: 13,
            message: "No value passed for parameter 'productBlockingReasons'"
        ]]]
        expect:
        r.inlineCandidates(findings, index, '', 3) == [[
            path: 'backend-services/beta-pss-composites/src/test/kotlin/SearchProductModifiersComponentTest.kt',
            line: 210,
            message: "No value passed for parameter 'productBlockingReasons'",
            kind: 'compile'
        ]]
    }

    def "inline guard rejects stale MR head"() {
        expect:
        r.canUseCurrentMrDiff([sha: 'abc'], 'abc')
        !r.canUseCurrentMrDiff([sha: 'new'], 'old')
    }
}
