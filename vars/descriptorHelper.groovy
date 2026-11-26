import groovy.json.JsonSlurperClassic

/**
 * descriptorHelper — testable core. Reads the line descriptor (resources/ci-line-descriptor.json)
 * and resolves the rendered job list for a product line. The seed (bootstrap_ci_from_config.groovy) iterates
 * resolveJobs(line) and emits Job DSL — keeping the untestable DSL shell thin and this logic unit-tested.
 *
 * Single source of truth for both lines: the descriptor carries ALPHA + BETA; BETA seeding loads alpha_ci's lib.
 * INERT until the seed is wired to it (flag-gated) and proven via the G5 temp-folder render.
 */

private descriptorCache = null

def load(script) {
    if (descriptorCache != null) { return descriptorCache }
    def text = null
    try {
        text = script.libraryResource('ci-line-descriptor.json')
    } catch (Exception e) {
        script.echo "descriptorHelper: libraryResource('ci-line-descriptor.json') failed (${e.class.simpleName}: ${e.message})"
    }
    if (!text?.trim()) {
        descriptorCache = [:]
        return descriptorCache
    }
    descriptorCache = new JsonSlurperClassic().parseText(text)
    return descriptorCache
}

def clearCache() { descriptorCache = null }

/** Per-line settings map (coreRepo, branches, channels, libRef, regex, webhookSecretRefs). */
def getLine(script, String line) {
    def d = load(script)
    return (d.lines ?: [:])[line] ?: [:]
}

/** Names of the configured product lines (e.g. ['ALPHA','BETA']). */
def getLineNames(script) {
    def d = load(script)
    return ((d.lines ?: [:]).keySet() as List)
}

/**
 * Resolve the job list to render for one product line. Returns a list of maps:
 *   [ path, scriptPath, copyArtifactPermission, trigger, isAlias, isNew ]
 * Rules (mirror CI_PIPELINE_LAYOUT_MAP.md):
 *  - line filtering: an entry with a `lines` array is included only if it contains `line`; no `lines` ⇒ all lines.
 *  - the canonical path is always emitted (the cross-call target).
 *  - if the entry is a human alias (roles contains 'alias') AND declares a distinct `alias` field, emit that too
 *    (e.g. Create_MockStand → Environment/common_install_ALPHA_BETA). Entries whose canonical IS the top-level name
 *    (Build_Full, mr-build, nightly, Smoke_Tests) need no second emission.
 */
def resolveJobs(script, String line) {
    def d = load(script)
    def out = []
    (d.jobModel ?: []).each { j ->
        def jLines = j.lines
        if (jLines && !jLines.contains(line)) { return }   // line-specific, not this line
        out << [
            path                  : j.canonical,
            scriptPath            : j.scriptPath,
            copyArtifactPermission: j.copyArtifactPermission ?: null,
            trigger               : resolveTrigger(script, j.trigger),
            isAlias               : false,
            isNew                 : (j['new'] ?: false)
        ]
        def roles = (j.roles ?: [])
        if (roles.contains('alias') && j.alias && j.alias != j.canonical) {
            out << [
                path                  : j.alias,
                scriptPath            : j.scriptPath,
                copyArtifactPermission: j.copyArtifactPermission ?: null,
                trigger               : resolveTrigger(script, j.trigger),
                isAlias               : true,
                isNew                 : (j['new'] ?: false)
            ]
        }
    }
    return out
}

String resolveTrigger(script, rawTrigger) {
    def trigger = rawTrigger?.toString()
    if (!trigger) {
        return null
    }
    if (!trigger.startsWith('cronConfig:')) {
        return trigger
    }
    def spec = trigger.substring('cronConfig:'.length())
    def splitAt = spec.indexOf('|')
    def key = splitAt >= 0 ? spec.substring(0, splitAt).trim() : spec.trim()
    def fallback = splitAt >= 0 ? spec.substring(splitAt + 1).trim() : ''
    def cron = fallback
    try {
        cron = script.configHelper.get(script, key, fallback)
    } catch (Exception e) {
        script.echo "descriptorHelper: config lookup '${key}' failed (${e.class.simpleName}: ${e.message}); using fallback"
    }
    cron = cron?.toString()?.trim()
    return cron ? "cron:${cron}" : null
}

/** Active trains: [ '<train>': <def map>, ... ] for the names listed in trains.active. */
def getActiveTrains(script) {
    def d = load(script)
    def t = (d.trains ?: [:])
    def defs = (t.defs ?: [:])
    def res = [:]
    (t.active ?: []).each { name -> if (defs[name]) { res[name] = defs[name] } }
    return res
}

return this
