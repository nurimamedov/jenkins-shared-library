import spock.lang.Specification
import spock.lang.Unroll

/**
 * Drift guard for the adapted test copies.
 *
 * The unit tests run against *adapted copies* of the pure helper logic under
 * `src/main/groovy/vars/` (the real `vars/*.groovy` can't compile standalone — they
 * carry the declarative pipeline DSL, jsl imports and pipeline steps). The risk
 * flagged is that an adapted copy silently drifts from the real helper, so the suite
 * keeps passing against stale logic.
 *
 * This guard fails the build if any method in an adapted copy no longer matches the real
 * helper in `vars/`. Comparison is whitespace-normalized (so harmless line-wrapping
 * differences don't trip it) and strips the two deliberate test adaptations: the `static`
 * modifier and `.toString()` (both added only so the pure methods are callable / map-equal
 * in plain Groovy). Methods that exist *only* in the real helper (live pipeline paths the
 * copy omits) are allowed — the copy is a subset, not a mirror of everything.
 */
class HelperDriftSpec extends Specification {

    static final File ADAPTED_DIR = new File('src/main/groovy/vars')
    static final File REAL_DIR = new File('../vars')

    @Unroll
    def "adapted copy '#adapted.name' does not drift from the real vars helper"() {
        given: "the matching real helper exists"
        def real = new File(REAL_DIR, adapted.name)
        assert real.exists() : "no real vars/${adapted.name} for adapted copy"

        when: "each adapted method is compared to the normalized real helper"
        def realNorm = normalize(real.text)
        def drifted = extractMethods(adapted.text).findAll { name, body -> !realNorm.contains(body) }.keySet()

        then: "no adapted method has drifted from the real helper"
        drifted.isEmpty()

        where:
        adapted << (ADAPTED_DIR.listFiles({ File d, String n -> n.endsWith('.groovy') } as FilenameFilter)
                        as List).sort { it.name }
    }

    // ---- helpers ----

    static String stripComments(String s) {
        s = s.replaceAll(/(?s)\/\*.*?\*\//, '')
        return s.readLines().collect { it.replaceAll(/\/\/.*$/, '') }.join('\n')
    }

    static String normalize(String s) {
        String t = stripComments(s)
        t = t.replaceAll(/\bstatic\s+/, '')
        t = t.replace('.toString()', '')
        return t.replaceAll(/\s+/, ' ').trim()
    }

    /** name -> normalized body, extracted by brace-matching from the (pure) adapted copy. */
    static Map<String, String> extractMethods(String src) {
        def lines = stripComments(src).readLines()
        def sig = ~/^\s*(?:@\w+\s+)*(?:(?:static|private|public|protected|final)\s+)*(?:def|void|String|Map|List|boolean|int|long|Object|BigDecimal|[A-Z][\w<>,\s]*?)\s+([a-zA-Z_]\w*)\s*\(/
        Map<String, String> out = [:]
        int i = 0
        while (i < lines.size()) {
            def m = sig.matcher(lines[i])
            if (m.find()) {
                int depth = 0
                boolean started = false
                StringBuilder buf = new StringBuilder()
                int j = i
                while (j < lines.size()) {
                    String line = lines[j]
                    buf.append(line).append('\n')
                    line.toCharArray().each { ch ->
                        if (ch == '{' as char) { depth++; started = true }
                        else if (ch == '}' as char) { depth-- }
                    }
                    j++
                    if (started && depth <= 0) break
                }
                if (started) {
                    out[m.group(1)] = normalize(buf.toString())
                    i = j
                    continue
                }
            }
            i++
        }
        return out
    }
}
