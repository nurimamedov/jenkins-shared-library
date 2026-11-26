// Test-only copy of impactAnalyzer's pure logic (the sh/git/python path needs a Jenkins runtime). See HelperDriftSpec.
static String baseRangeExpr(boolean baseIsRef) {
    return baseIsRef ? '$DIFF_BASE' : 'origin/$DIFF_BASE'
}

/** Pure (unit-tested): map impacted modules to integration test patterns via a mapping. */
static List mapModulesToTests(Map mapping, List modules) {
    def out = new LinkedHashSet()
    (modules ?: []).each { m -> ((mapping ?: [:])[m] ?: []).each { out << it } }
    return out.toList()
}
