import spock.lang.Specification
import groovy.json.JsonOutput

class AllureDeltaHelperSpec extends Specification {

    def helper = new allureDeltaHelper()

    private static class PipelineScriptStub {
        Map files = [:]

        void writeJSON(Map args) {
            files[args.file.toString()] = JsonOutput.toJson(args.json)
        }

        String readFile(String file) {
            return files[file].toString()
        }
    }

    private Map result(String fullName, String status, Map labels = [:], long start = 0, String historyId = null) {
        return [fullName: fullName, historyId: historyId, status: status, start: start,
                labels: labels.collect { k, v -> [name: k, value: v] }]
    }

    def "labelValue reads a label by name"() {
        given:
        def labels = [[name: 'testClass', value: 'Foo'], [name: 'testMethod', value: 'bar']]
        expect:
        helper.labelValue(labels, 'testClass') == 'Foo'
        helper.labelValue(labels, 'missing') == ''
        helper.labelValue(null, 'testClass') == ''
    }

    def "failedSet keeps only failed fullNames, not passed/broken/skipped"() {
        given:
        def described = [
            result('A', 'failed'), result('B', 'passed'),
            result('C', 'broken'), result('D', 'failed'), result('E', 'skipped')]
        expect:
        helper.failedSet(described) == ['A', 'D'] as Set
    }

    def "newRegressions subtracts the baseline (chronic) failures"() {
        expect:
        helper.newRegressions(['A', 'B', 'C'] as Set, ['A'] as Set) == ['B', 'C'] as Set
        helper.newRegressions(['A', 'B'] as Set, [] as Set) == ['A', 'B'] as Set   // no baseline -> all new
        helper.newRegressions(['A'] as Set, ['A', 'X'] as Set) == [] as Set
    }

    def "mavenFilters takes the method from fullName, not from the display-name testMethod label"() {
        given:
        def described = [
            result('com.x.FooTest.bar', 'failed', [testClass: 'com.x.FooTest', testMethod: 'CASE 1. Имя, с запятой']),
            result('com.x.FooTest.baz', 'failed', [testClass: 'com.x.FooTest', testMethod: 'baz']),
            result('com.x.NoLabels',    'failed', [:])]
        when:
        def filters = helper.mavenFilters(described, ['com.x.FooTest.bar', 'com.x.FooTest.baz', 'com.x.NoLabels'] as Set)
        then:
        filters == ['com.x.FooTest#bar', 'com.x.FooTest#baz']
    }

    def "methodName rejects names surefire cannot select"() {
        expect:
        helper.methodName(fullName, testClass) == expected
        where:
        fullName                 | testClass     || expected
        'com.x.FooTest.case1'    | 'com.x.FooTest' || 'case1'
        'com.x.FooTest.a b, c'   | 'com.x.FooTest' || ''
        'com.y.Other.case1'      | 'com.x.FooTest' || ''
        'com.x.FooTest.case1'    | ''              || ''
        null                     | 'com.x.FooTest' || ''
    }

    def "surefireSelector groups methods per class"() {
        expect:
        helper.surefireSelector(['com.x.A#one', 'com.x.B#two', 'com.x.A#three', 'com.x.A#one', 'broken']) ==
            'com.x.A#one+three,com.x.B#two'
        helper.surefireSelector([]) == ''
    }

    def "candidateIndex keys by historyId and remembers the newest pre-rerun start"() {
        given:
        def described = [
            result('P.run', 'failed', [:], 100, 'h1'),
            result('P.run', 'passed', [:], 300, 'h2'),    // other invocation, passed later
            result('S.one', 'failed', [:], 50),           // no historyId -> fullName
            result('X.old', 'failed', [:], 10, 'hx')]     // chronic, not a regression
        when:
        def index = helper.candidateIndex(described, ['P.run', 'S.one'] as Set)
        then:
        index == [h1: [fullName: 'P.run', lastStart: 100L], 'S.one': [fullName: 'S.one', lastStart: 50L]]
    }

    def "classify without a rerun confirms nothing"() {
        given:
        def described = [
            result('P.run', 'failed', [:], 100, 'h1'),
            result('P.run', 'passed', [:], 300, 'h2'),
            result('S.one', 'failed', [:], 50)]
        def index = helper.candidateIndex(described, ['P.run', 'S.one'] as Set)
        when:
        def outcome = helper.classify(described, index)
        then:
        outcome.confirmed.isEmpty()
        outcome.flaky.isEmpty()
        outcome.unconfirmed == ['P.run', 'S.one'] as Set
    }

    def "classify uses only results newer than the first run"() {
        given:
        def first = [
            result('B.flaky', 'failed', [:], 100, 'hb'),
            result('C.real',  'failed', [:], 100, 'hc'),
            result('D.brk',   'failed', [:], 100, 'hd'),
            result('E.skip',  'failed', [:], 100, 'he')]
        def index = helper.candidateIndex(first, ['B.flaky', 'C.real', 'D.brk', 'E.skip'] as Set)
        def afterRerun = first + [
            result('B.flaky', 'passed', [:], 200, 'hb'),
            result('C.real',  'failed', [:], 200, 'hc'),
            result('D.brk',   'broken', [:], 200, 'hd')]
        when:
        def outcome = helper.classify(afterRerun, index)
        then:
        outcome.confirmed == ['C.real', 'D.brk'] as Set
        outcome.flaky == ['B.flaky'] as Set
        outcome.unconfirmed == ['E.skip'] as Set
    }

    def "classify keeps a parameterized test confirmed when one invocation still fails"() {
        given:
        def first = [
            result('P.run', 'failed', [:], 100, 'h1'),
            result('P.run', 'failed', [:], 110, 'h2'),
            result('P.run', 'passed', [:], 120, 'h3')]   // last-started invocation passed
        def index = helper.candidateIndex(first, ['P.run'] as Set)
        def afterRerun = first + [
            result('P.run', 'passed', [:], 200, 'h1'),
            result('P.run', 'failed', [:], 210, 'h2'),
            result('P.run', 'passed', [:], 220, 'h3')]
        when:
        def outcome = helper.classify(afterRerun, index)
        then:
        index.keySet() == ['h1', 'h2'] as Set
        outcome.confirmed == ['P.run'] as Set
        outcome.flaky.isEmpty()
        outcome.unconfirmed.isEmpty()
    }

    def "end-to-end pure path: clean run vs baseline yields zero candidates"() {
        given:
        def described = [result('A', 'failed'), result('B', 'passed')]
        def baseline = ['A'] as Set   // A is chronic
        when:
        def regressions = helper.newRegressions(helper.failedSet(described), baseline)
        then:
        regressions.isEmpty()
        helper.mavenFilters(described, regressions) == []
    }

    def "candidate json is serialized through pipeline steps for Jenkins sandbox"() {
        given:
        def script = new PipelineScriptStub()

        when:
        def json = helper.jsonViaPipelineSteps(script, '.delta-candidates.json', ['A', 'B'])

        then:
        json == '["A","B"]'
        script.files['.delta-candidates.json'] == '["A","B"]'
    }
}
