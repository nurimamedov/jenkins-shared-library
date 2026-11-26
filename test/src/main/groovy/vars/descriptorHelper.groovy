import groovy.json.JsonSlurperClassic

def descriptorCache = null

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

def getLine(script, String line) {
    def d = load(script)
    return (d.lines ?: [:])[line] ?: [:]
}

def getLineNames(script) {
    def d = load(script)
    return ((d.lines ?: [:]).keySet() as List)
}

def resolveJobs(script, String line) {
    def d = load(script)
    def out = []
    (d.jobModel ?: []).each { j ->
        def jLines = j.lines
        if (jLines && !jLines.contains(line)) { return }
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

def getActiveTrains(script) {
    def d = load(script)
    def t = (d.trains ?: [:])
    def defs = (t.defs ?: [:])
    def res = [:]
    (t.active ?: []).each { name -> if (defs[name]) { res[name] = defs[name] } }
    return res
}
