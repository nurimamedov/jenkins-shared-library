import spock.lang.Specification

class ImpactAnalyzerSpec extends Specification {
    def ia = new impactAnalyzer()
    def "branch base diffs against origin/<branch>"() {
        expect: ia.baseRangeExpr(false) == 'origin/$DIFF_BASE'
    }
    def "commit base diffs against the ref directly"() {
        expect: ia.baseRangeExpr(true) == '$DIFF_BASE'
    }

    def "mapModulesToTests unions the patterns for impacted modules"() {
        given:
        def mapping = ['m1': ['**/A*', '**/a/**'], 'm2': ['**/B*'], 'm3': ['**/A*']]
        expect:
        ia.mapModulesToTests(mapping, ['m1', 'm2']) == ['**/A*', '**/a/**', '**/B*']
        ia.mapModulesToTests(mapping, ['m1', 'm3']) == ['**/A*', '**/a/**']   // dedup
        ia.mapModulesToTests(mapping, ['none']) == []
        ia.mapModulesToTests([:], ['m1']) == []
    }
}
