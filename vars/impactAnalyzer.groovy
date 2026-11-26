#!/usr/bin/env groovy
/**
 * impactAnalyzer.groovy — calculate impacted Maven modules from a git diff via a shared
 * Python script loaded with libraryResource.
 *
 * @param baseIsRef false -> diffBase is a branch (diff against origin/<diffBase>)
 *                  true  -> diffBase is a raw ref/commit (diff against it directly) — used
 *                           by the develop smart-build against the last-built commit.
 */
def calculateImpactedModules(script, String diffBase, boolean baseIsRef = false) {
    def pyScript = script.libraryResource('calculate_impacted_modules.py')
    script.writeFile file: '.ci_impact_calc.py', text: pyScript

    def baseExpr = baseRangeExpr(baseIsRef)   // base passed via env DIFF_BASE (no injection/interp bugs)
    def result = script.withEnv(["DIFF_BASE=${diffBase}"]) {
        script.sh(returnStdout: true, script: """
            set -euo pipefail
            git diff --name-only "${baseExpr}...HEAD" > .changed_files
            PYTHON_BIN=\$(command -v python3 || command -v python)
            if [ -z "\$PYTHON_BIN" ]; then
                echo "python3/python is required to calculate impacted modules" >&2
                exit 1
            fi
            "\$PYTHON_BIN" .ci_impact_calc.py --changed-files .changed_files
        """).trim()
    }

    script.sh "rm -f .ci_impact_calc.py .changed_files"
    return result
}

/** Pure: how to reference the diff base in the shell (env DIFF_BASE). Unit-tested. */
static String baseRangeExpr(boolean baseIsRef) {
    return baseIsRef ? '$DIFF_BASE' : 'origin/$DIFF_BASE'
}

/** Pure (unit-tested): map impacted modules to integration test patterns via a mapping. */
static List mapModulesToTests(Map mapping, List modules) {
    def out = new LinkedHashSet()
    (modules ?: []).each { m -> ((mapping ?: [:])[m] ?: []).each { out << it } }
    return out.toList()
}
