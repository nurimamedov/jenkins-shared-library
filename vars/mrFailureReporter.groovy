/**
 * mrFailureReporter turns a failed MR build into a compact, actionable summary:
 * failed Maven module, compile file:line errors, failing tests, Maven infra/dependency
 * causes, BFA causes, or last distinct error lines. It also can post conservative inline
 * GitLab discussions when the failing line is still present in the current MR diff.
 *
 * No @Library annotation (R2: a vars helper must not carry one).
 */

// ---- pure parsers (unit-tested) ----

static String classifyFailingModule(String log) {
    if (!log) { return '' }
    def m = (log =~ /(?m)\[ERROR\]\s+Failed to execute goal.*?on project\s+(\S+?):/)
    if (m.find()) { return m.group(1) }
    def building = ''
    def firstError = log.indexOf('[ERROR]')
    def scope = firstError >= 0 ? log.substring(0, firstError) : log
    def bm = (scope =~ /(?m)^\[INFO\]\s+Building\s+(.+?)\s+\S+\s*$/)
    while (bm.find()) { building = bm.group(1).trim() }
    return building
}

static List parseCompileErrors(String log, int limit = 10) {
    if (!log) { return [] }
    def out = []
    def seen = [] as Set

    def ktParen = (log =~ /(?m)\[ERROR\]\s+(\S+\.kts?):\s*\(\s*(\d+)\s*,\s*(\d+)\s*\):\s*(.*)$/)
    while (ktParen.find()) {
        addCompileError(out, seen, ktParen.group(1), ktParen.group(2), ktParen.group(3), ktParen.group(4))
    }

    def ktBracket = (log =~ /(?m)\[ERROR\]\s+(\S+\.kts?):\[(\d+),(\d+)\]\s*(.*)$/)
    while (ktBracket.find()) {
        addCompileError(out, seen, ktBracket.group(1), ktBracket.group(2), ktBracket.group(3), ktBracket.group(4))
    }

    def jc = (log =~ /(?m)\[ERROR\]\s+(\S+\.java):\[(\d+),(\d+)\]\s*(.*)$/)
    while (jc.find()) {
        addCompileError(out, seen, jc.group(1), jc.group(2), jc.group(3), jc.group(4))
    }
    return out.take(limit)
}

static void addCompileError(List out, Set seen, String file, String line, String col, String message) {
    def key = "${file}:${line}:${col}".toString()
    if (seen.add(key)) {
        out << [file: file, line: line as int, col: col as int, message: (message ?: '').trim()]
    }
}

static List parseJUnitFailures(String xml, int limit = 10) {
    if (!xml?.trim()) { return [] }
    def out = []
    def suite
    try {
        suite = new XmlSlurper(false, false).parseText(xml)
    } catch (Exception e) {
        return []
    }
    def testcases = []
    suite.testcase.each { testcases << it }
    suite.testsuite.testcase.each { testcases << it }
    testcases.findAll { it.failure.size() > 0 || it.error.size() > 0 }.each { tc ->
        if (out.size() >= limit) { return }
        def fe = tc.failure.size() > 0 ? tc.failure[0] : tc.error[0]
        def trace = fe.text() ?: ''
        def frame = firstProductFrame(trace)
        out << [
            className: tc.@classname.text(),
            test     : tc.@name.text(),
            message  : (fe.@message.text() ?: '').trim(),
            frame    : frame,
            location : parseFrameLocation(frame)
        ]
    }
    return out
}

static List parseConsoleTestFailures(String log, int limit = 10) {
    if (!log) { return [] }
    def out = []
    def seen = [] as Set
    def m = (log =~ /(?m)\[ERROR\]\s+(.+?Test\..+?):(\d+)\s*(.*)$/)
    while (m.find() && out.size() < limit) {
        def key = "${m.group(1)}:${m.group(2)}".toString()
        if (seen.add(key)) {
            out << [
                className: '',
                test     : m.group(1).trim(),
                message  : (m.group(3) ?: '').trim(),
                frame    : '',
                location : [file: '', line: m.group(2) as int]
            ]
        }
    }
    return out
}

static String firstProductFrame(String trace) {
    if (!trace) { return '' }
    def lines = trace.readLines().collect { it.trim() }.findAll { it.startsWith('at ') }
    def prod = lines.find { it =~ /at\s+(com\.example\.|ru\.|com\.company\.)/ }
    return (prod ?: (lines ? lines[0] : '')).toString()
}

static Map parseFrameLocation(String frame) {
    if (!frame) { return [:] }
    def m = (frame =~ /\(([^():]+\.(?:java|kt|groovy)):(\d+)\)/)
    if (!m.find()) { return [:] }
    return [file: m.group(1), line: m.group(2) as int]
}

static List parseMavenCauses(String log, int limit = 5) {
    if (!log) { return [] }
    def out = []
    def seen = [] as Set
    def patterns = [
        [type: 'ci-config', regex: /(?m)^.*Could not find the Maven .*settings\.xml config file.*$/],
        [type: 'dependency', regex: /(?m)^.*Could not resolve dependencies for project.*$/],
        [type: 'dependency', regex: /(?m)^.*Could not find artifact\s+.+$/],
        [type: 'dependency', regex: /(?m)^.*Non-resolvable parent POM.+$/],
        [type: 'dependency', regex: /(?m)^.*Module was compiled with an incompatible version of Kotlin\..*$/]
    ]
    patterns.each { p ->
        def m = (log =~ p.regex)
        while (m.find() && out.size() < limit) {
            def msg = stripLogPrefix(m.group(0)).trim()
            if (seen.add("${p.type}:${msg}".toString())) {
                out << [type: p.type, message: msg]
            }
        }
    }
    return out
}

static String parseBfaCause(String log) {
    if (!log) { return '' }
    def m = (log =~ /(?m)^.*\[BFA\].*?:\s*(.+?)\s*$/)
    if (m.find()) { return m.group(1).trim() }
    return ''
}

static List lastErrors(String log, int n = 5) {
    if (!log) { return [] }
    def errs = log.readLines().findAll { it.contains('[ERROR]') || it.startsWith('ERROR:') }
        .collect { stripLogPrefix(it).trim() }.findAll { it }
    def distinct = errs.unique()
    return distinct.size() <= n ? distinct : distinct[-n..-1]
}

static String stripLogPrefix(String line) {
    if (!line) { return '' }
    return line.replaceFirst(/^\[[0-9T:\.\-]+Z\]\s*/, '').trim()
}

static String redact(String s) {
    if (!s) { return s }
    return s
        .replaceAll(/glpat-[A-Za-z0-9_\-\.]+/, 'glpat-***')
        .replaceAll(/(?i)(authorization:\s*(?:basic|bearer)\s+)\S+/, '$1***')
        .replaceAll(/([A-Za-z][A-Za-z0-9+.\-]*:\/\/[^:\/\s]+:)[^@\s]+@/, '$1***@')
        .replaceAll(/(?i)((?:password|token|secret|api[_-]?key)\s*[=:]\s*)\S+/, '$1***')
}

static String render(Map findings, int cap = 3500) {
    def sb = new StringBuilder()
    def module = findings?.module
    sb.append(module ? "**Failed module:** `${module}`\n" : "**Build failed**\n")

    def compiles = (findings?.compileErrors ?: []) as List
    def tests = (findings?.testFailures ?: []) as List
    def mavenCauses = (findings?.mavenCauses ?: []) as List
    if (compiles) {
        sb.append("**Compile errors:**\n")
        compiles.take(5).each { e -> sb.append("- `${e.file}:${e.line}:${e.col}` ${e.message}\n") }
    } else if (tests) {
        sb.append("**Failing tests:**\n")
        tests.take(5).each { t ->
            def cls = (t.className ?: '').tokenize('.')[-1] ?: t.className
            def name = cls ? "${cls}.${t.test}" : t.test
            sb.append("- `${name}`")
            if (t.message) { sb.append(" -- ${t.message}") }
            if (t.frame) { sb.append(" (`${t.frame}`)") }
            sb.append('\n')
        }
    } else if (mavenCauses) {
        sb.append("**Cause:**\n")
        mavenCauses.take(5).each { c -> sb.append("- `${c.type}` ${c.message}\n") }
    } else if (findings?.bfaCause) {
        sb.append("**Cause:** ${findings.bfaCause}\n")
    } else if (findings?.lastErrors) {
        sb.append("**Last errors:**\n")
        (findings.lastErrors as List).each { sb.append("- ${it}\n") }
    } else {
        sb.append("Could not classify the failure -- see the console log.\n")
    }
    def text = redact(sb.toString())
    if (text.length() > cap) { text = text.substring(0, cap - 20) + "\n... (truncated)" }
    return text
}

static Map analyze(String log, List surefireXmls = []) {
    def findings = [module: classifyFailingModule(log)]
    def compiles = parseCompileErrors(log)
    if (compiles) { findings.compileErrors = compiles; return findings }

    def tests = []
    (surefireXmls ?: []).each { xml -> tests.addAll(parseJUnitFailures(xml)) }
    tests.addAll(parseConsoleTestFailures(log))
    if (tests) { findings.testFailures = tests.take(10); return findings }

    def mavenCauses = parseMavenCauses(log)
    if (mavenCauses) { findings.mavenCauses = mavenCauses; return findings }

    def bfa = parseBfaCause(log)
    if (bfa) { findings.bfaCause = bfa; return findings }
    findings.lastErrors = lastErrors(log)
    return findings
}

@NonCPS
static String normalizeRepoPath(String file, String workspace = '') {
    if (!file) { return '' }
    def path = file.replace('\\', '/')
    if (path.contains('!') || path.contains('/.m2/repository/')) { return '' }
    if (workspace) {
        def ws = workspace.replace('\\', '/').replaceAll(/\/+$/, '')
        if (path == ws) { return '' }
        if (path.startsWith(ws + '/')) { return path.substring(ws.length() + 1) }
    }
    for (String marker : ['/mr-build/', '/build_for_push_and_merge_request/', '/Generic_Publish_product_to_Artifactory/']) {
        if (path.contains(marker)) {
            return path.substring(path.indexOf(marker) + marker.length())
        }
    }
    return path.startsWith('/') ? '' : path
}

@NonCPS
static Map buildChangedLineIndex(List changes) {
    def index = [:].withDefault { [] as Set }
    (changes ?: []).each { c ->
        def newPath = mapValue(c, 'new_path') ?: mapValue(c, 'newPath')
        if (!newPath) { return }
        parseDiffNewLines((mapValue(c, 'diff') ?: '').toString()).each { line -> index[newPath.toString()] << line }
    }
    return index
}

@NonCPS
static Set parseDiffNewLines(String diff) {
    def lines = [] as Set
    Integer newLine = null
    (diff ?: '').readLines().each { row ->
        def h = (row =~ /^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@/)
        if (h.find()) {
            newLine = h.group(1) as int
            return
        }
        if (newLine == null || row.startsWith('\\')) { return }
        if (row.startsWith('+') && !row.startsWith('+++')) {
            lines << newLine
            newLine++
        } else if (row.startsWith('-') && !row.startsWith('---')) {
            return
        } else {
            lines << newLine
            newLine++
        }
    }
    return lines
}

@NonCPS
static Object mapValue(Object value, String key) {
    if (!(value instanceof Map)) { return null }
    return ((Map) value).get(key)
}

@NonCPS
static String resolveChangedPathByBasename(Map changedLineIndex, String basename, int line) {
    if (!basename || !changedLineIndex) { return '' }
    def matches = changedLineIndex.keySet().findAll { it.endsWith('/' + basename) && changedLineIndex[it].contains(line) }
    return matches.size() == 1 ? matches[0] : ''
}

@NonCPS
static List inlineCandidates(Map findings, Map changedLineIndex, String workspace = '', int limit = 3) {
    def out = []
    ((findings?.compileErrors ?: []) as List).each { e ->
        def path = normalizeRepoPath(e.file?.toString(), workspace)
        def changedLines = path ? (changedLineIndex[path] ?: ([] as Set)) : ([] as Set)
        if (path && changedLines.contains(e.line as int)) {
            out << [path: path, line: e.line as int, message: "${e.message}", kind: 'compile']
        }
    }
    if (!out) {
        ((findings?.testFailures ?: []) as List).each { t ->
            def loc = t.location ?: [:]
            def path = normalizeRepoPath(loc.file?.toString(), workspace)
            if (!path && loc.file) { path = resolveChangedPathByBasename(changedLineIndex, loc.file.toString(), loc.line as int) }
            def changedLines = path ? (changedLineIndex[path] ?: ([] as Set)) : ([] as Set)
            if (path && changedLines.contains(loc.line as int)) {
                out << [path: path, line: loc.line as int, message: "${t.test}${t.message ? ' -- ' + t.message : ''}", kind: 'test']
            }
        }
    }
    return out.take(limit)
}

@NonCPS
static List compileInlineCandidates(Map findings, String workspace = '', int limit = 3) {
    def out = []
    def compiles = findings?.get('compileErrors') instanceof List ? (List) findings.get('compileErrors') : []
    for (Object item : compiles) {
        if (!(item instanceof Map)) { continue }
        Map e = (Map) item
        def path = normalizeRepoPath((e.get('file') ?: '').toString(), workspace)
        if (!path) { continue }
        out << [path: path, line: e.get('line') as int, message: "${e.get('message') ?: ''}", kind: 'compile']
        if (out.size() >= limit) { break }
    }
    return out
}

@NonCPS
static boolean canUseCurrentMrDiff(Map mrInfo, String buildCommit) {
    if (!mrInfo || !buildCommit) { return false }
    def refs = mapValue(mrInfo, 'diff_refs')
    def currentHead = mapValue(mrInfo, 'sha') ?: mapValue(refs, 'head_sha')
    return currentHead && currentHead.toString() == buildCommit.toString()
}

// ---- impure surface ----

def report(script, Map opts = [:]) {
    if (!(script.configHelper.get(script, 'mr.failure.report.enabled', 'false')).toString().trim().toBoolean()) {
        script.echo 'mrFailureReporter disabled (mr.failure.report.enabled=false).'
        return
    }
    try {
        def log = opts.log ?: script.currentBuild.rawBuild.getLog(4000).join('\n')
        def xmls = []
        try {
            (script.findFiles(glob: opts.surefireGlob ?: '**/target/*-reports/TEST-*.xml') ?: []).each { f ->
                xmls << script.readFile(file: f.path, encoding: 'UTF-8')
            }
        } catch (Exception ignored) { }
        def findings = analyze(log, xmls)
        def body = render(findings)
        def iid = opts.mrIid ?: script.env.gitlabMergeRequestIid
        script.mattermostHelper.sendSimpleNotification(
            status: 'FAILURE',
            mrInfo: opts.mrInfo,
            dedupeKey: "mr-${iid}-checkmr",
            title: 'MR build failed',
            text: body,
            fallbackChannel: opts.fallbackChannel ?: script.configHelper.getMattermostChannel(script),
            webhookCredentialId: script.configHelper.getMattermostCredential(script)
        )

        def projectId = opts.mrProjectId
        def credential = opts.mrCredential
        boolean wantComment = opts.containsKey('postComment') ? opts.postComment : (projectId && credential)
        if (wantComment && projectId && iid && credential) {
            postMrSummary(script, projectId.toString(), iid.toString(), credential.toString(), body)
        }

        boolean wantInline = script.configHelper.get(script, 'mr.failure.inline.enabled', 'false').toString().trim().toBoolean()
        if (wantInline && projectId && iid && credential && opts.mrInfo) {
            postInlineFindings(script, findings, opts.mrInfo as Map, projectId.toString(), iid.toString(), credential.toString())
        }
    } catch (Exception e) {
        script.echo "mrFailureReporter failed (${e.class.simpleName}: ${e.message}); falling back to console."
    }
}

def postMrSummary(script, String projectId, String iid, String credential, String body) {
    try {
        def buildUrl = script.env.BUILD_URL ?: ''
        def comment = "**MR build failed** -- errors/exceptions found:\n\n${body}" + (buildUrl ? "\n\nFull log: ${buildUrl}console" : '')
        script.gitlabHelper.postMRThread(script, comment, projectId, iid, credential)
    } catch (Exception ce) {
        script.echo "mrFailureReporter: could not post MR comment (${ce.class.simpleName}: ${ce.message})."
    }
}

def postInlineFindings(script, Map findings, Map mrInfo, String projectId, String iid, String credential) {
    try {
        def buildCommit = script.env.gitlabCommitSha ?: script.env.GIT_COMMIT
        if (!canUseCurrentMrDiff(mrInfo, buildCommit)) {
            script.echo "mrFailureReporter: inline skipped because MR head does not match build commit."
            return
        }
        def refs = mapValue(mrInfo, 'diff_refs') instanceof Map ? (Map) mapValue(mrInfo, 'diff_refs') : [:]
        if (!mapValue(refs, 'base_sha') || !mapValue(refs, 'head_sha') || !mapValue(refs, 'start_sha')) {
            script.echo "mrFailureReporter: inline skipped because MR diff_refs are missing."
            return
        }
        int maxComments = script.configHelper.get(script, 'mr.failure.inline.max_comments', '3').toString() as int
        def candidates = compileInlineCandidates(findings, script.env.WORKSPACE ?: '', maxComments)
        candidates.each { c ->
            def buildUrl = script.env.BUILD_URL ?: ''
            def marker = "<!-- ci-mr-failure:${buildUrl}:${c.path}:${c.line}:${c.kind} -->"
            def text = "${marker}\nCI ${c.kind} failure: ${redact(c.message)}" + (buildUrl ? "\n\nFull log: ${buildUrl}console" : '')
            script.gitlabHelper.postInlineDiscussion(script, projectId, iid, credential, c.path.toString(), c.line as int, text, mapValue(refs, 'base_sha').toString(), mapValue(refs, 'head_sha').toString(), mapValue(refs, 'start_sha').toString())
        }
        if (!candidates) {
            script.echo "mrFailureReporter: inline skipped because no compile error line was parsed."
        }
    } catch (Exception e) {
        script.echo "mrFailureReporter: inline reporting failed (${e.class.simpleName}: ${e.message})."
    }
}

return this
