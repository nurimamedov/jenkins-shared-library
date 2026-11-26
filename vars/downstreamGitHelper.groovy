def commitForRepository(def buildResult, String repositorySuffix) {
    def suffix = repositorySuffix?.trim()
    if (buildResult == null || !suffix) {
        return ''
    }

    try {
        def matches = (buildResult.rawBuild?.actions ?: []).findAll { action ->
            def remoteUrls = action?.remoteUrls
            remoteUrls?.size() == 1 &&
                remoteUrls.any { it?.toString()?.endsWith(suffix) } &&
                action?.lastBuiltRevision?.sha1?.name
        }
        return matches ? matches.last().lastBuiltRevision.sha1.name.toString().trim() : ''
    } catch (Throwable ignored) {
        return ''
    }
}
