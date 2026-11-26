def parseFirstParentLog(String text) {
    if (!text?.trim()) {
        return []
    }
    return text.readLines().findAll { it?.trim() }.take(3).collect { line ->
        def parts = line.split('\\t', 4)
        def parents = parts.size() > 2 ? parts[2] : ''
        def subject = parts.size() > 3 ? parts[3] : ''
        def change = [
            sha           : parts.size() > 0 ? parts[0] : '',
            committedAtUtc: epochUtc(parts.size() > 1 ? parts[1] : ''),
            subject       : subject,
            kind          : parentCount(parents) > 1 ? 'merge' : 'direct'
        ]
        def sourceBranch = mergeSourceBranch(subject)
        if (sourceBranch) {
            change.sourceBranch = sourceBranch
        }
        change.findAll { key, value -> value != null && value.toString() }
    }
}

def parentCount(String parents) {
    parents?.trim() ? parents.trim().split(/\s+/).size() : 0
}

def parseLeftRightCount(String text) {
    def values = (text ?: '').trim().split(/\s+/).findAll { it }
    [
        ahead : positiveInt(values.size() > 0 ? values[0] : null),
        behind: positiveInt(values.size() > 1 ? values[1] : null)
    ]
}

def comparisonStatus(int ahead, int behind) {
    if (ahead > 0) {
        return 'diverged'
    }
    return behind > 0 ? 'behind' : 'current'
}

def mergeSourceBranch(String subject) {
    if (!subject) {
        return ''
    }
    def matcher = subject =~ /(?i)^Merge branch ['\"]([^'\"]+)['\"]/
    matcher.find() ? matcher.group(1) : ''
}

def epochUtc(String value) {
    try {
        def millis = Long.parseLong(value ?: '0') * 1000L
        def formatter = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'")
        formatter.setTimeZone(TimeZone.getTimeZone('UTC'))
        return formatter.format(new Date(millis))
    } catch (NumberFormatException ignored) {
        return null
    }
}

def positiveInt(value) {
    try {
        return Math.max(Integer.parseInt(value?.toString() ?: '0'), 0)
    } catch (NumberFormatException ignored) {
        return 0
    }
}

return this
