@groovy.transform.Field
def version = '1.0'

/**
 * Parses the POM file and extracts the product version, removing -SNAPSHOT if present.
 * Also sets generic environment variables for consistency.
 */
def parse(script, String pomFile = 'pom.xml') {
    if (!script.fileExists(pomFile)) {
        script.error "POM file not found at ${pomFile}"
    }

    def pom = script.readMavenPom file: pomFile
    def fullVersion = pom.version
    def cleanVersion = fullVersion.replaceAll("-SNAPSHOT\$", "").trim()
    def javaVersion = pom.getProperties().getProperty('java-version')

    // Standardize Env Vars
    script.env.PRODUCT_VERSION = cleanVersion
    script.env.PRODUCT_VERSION_FULL = fullVersion
    
    return [
        version: cleanVersion,
        fullVersion: fullVersion,
        javaVersion: javaVersion
    ]
}

/**
 * Calculates the final product version (PRODUCT_VERSION_EXT) based on inputs.
 * Priority:
 * 1. SPECIFIC_BUILD_NUMBER (if present) -> 1.2.3-build-123
 * 2. develop/release branch -> 1.2.3 (clean)
 * 3. feature/bugfix branch -> 1.2.3-branch-name-slug
 */
def calculateVersion(script, String branchName, String baseVersion, String specificBuildNumber = '') {
    // 1. Specific Build Number override
    if (specificBuildNumber && !specificBuildNumber.isEmpty()) {
        return "${baseVersion}-${specificBuildNumber}"
    }

    // 2. Standard Branch Logic
    if (branchName.startsWith('develop') || branchName.startsWith('release')) {
        return baseVersion
    } else {
        // 3. Feature/Bugfix logic
        def suffix = branchName.replace('/', '-').replace('_', '-')
                               .replace("-${baseVersion}", '')
                               .replace("bugfix-", '').replace("feature-", '')
        return "${baseVersion}-${suffix}"
    }
}

/**
 * Deprecated: Use calculateVersion instead.
 * Kept for backward compatibility if used anywhere.
 */

def calculateSuffix(script, String branchName, String baseVersion) {
    return calculateVersion(script, branchName, baseVersion, "")
}

/**
 * Captures exact built commit metadata from the current checkout.
 *
 * By default this helper is best-effort and returns [:] on capture failures so
 * registry reporting cannot break an install. Pass failOnError: true in tests
 * or explicit hard gates.
 */
def captureBuiltCommit(script, String repoKey, Map args = [:]) {
    def repo = normalizeRepoKey(repoKey)
    if (!repo) {
        return captureFailure(script, "unsupported product repo key: ${repoKey}", args)
    }

    def prefix = repoFieldPrefix(repo)
    def checkoutDir = firstText(args.dir, args.checkoutDir, args.path)

    try {
        def commit = firstText(args.commit, args.sha, args.gitCommit)
        if (!commit && !checkoutDir) {
            commit = firstText(script?.env?.GIT_COMMIT)
        }
        if (!commit) {
            commit = gitStdout(script, 'git rev-parse HEAD', checkoutDir)
        }

        def branch = firstText(args.branch, args.branchName)
        if (!branch && !checkoutDir) {
            branch = firstText(script?.env?.BRANCH_NAME, script?.env?.GIT_BRANCH)
        }
        if (!branch) {
            branch = gitStdout(script, 'git rev-parse --abbrev-ref HEAD', checkoutDir)
        }

        def commitAt = firstText(args.commitAtUtc, args.commitAt)
        if (!commitAt) {
            commitAt = gitStdout(script, "git log -1 --format=%cI ${shellSingleQuote(commit)}", checkoutDir)
        }

        def builtMergeCount = firstText(args.builtMergeCount, args.mergeCount)
        if (!builtMergeCount) {
            builtMergeCount = gitStdout(script, "git rev-list --merges --count ${shellSingleQuote(commit)}", checkoutDir)
        }

        def result = [:]
        result["${prefix}Branch"] = branch
        result["${prefix}Commit"] = commit
        result["${prefix}CommitAt"] = commitAt
        result["${prefix}BuiltMergeCount"] = parseInteger(builtMergeCount)
        def imageDigest = firstText(args.imageDigest)
        if (imageDigest) {
            result["${prefix}ImageDigest"] = imageDigest
        }
        def commonPinBranch = firstText(args.commonPinBranch)
        if (repo == 'common' && commonPinBranch) {
            result.commonPinBranch = commonPinBranch
        }

        return result.findAll { key, value -> value != null && (!(value instanceof String) || value.trim()) }
    } catch (Throwable e) {
        return captureFailure(script, "could not capture ${repo} built commit metadata: ${e.message}", args)
    }
}

private Map captureFailure(script, String message, Map args = [:]) {
    if (parseBoolean(args?.failOnError)) {
        script.error(message)
    }
    script.echo "WARNING: ${message}"
    return [:]
}

private String normalizeRepoKey(Object value) {
    def raw = firstText(value).toLowerCase().replace('-', '_')
    if (raw in ['alpha', 'alpha_core']) {
        return 'alpha_core'
    }
    if (raw in ['beta', 'beta_core']) {
        return 'beta_core'
    }
    if (raw == 'common') {
        return 'common'
    }
    return ''
}

private String repoFieldPrefix(String repo) {
    if (repo == 'alpha_core') {
        return 'alpha'
    }
    if (repo == 'beta_core') {
        return 'beta'
    }
    return 'common'
}

private String gitStdout(script, String command, String checkoutDir = '') {
    def cdCommand = checkoutDir ? "cd ${shellSingleQuote(checkoutDir)}\n" : ''
    return script.sh(
        script: """
            set +x
            ${cdCommand}${command}
        """.stripIndent(),
        label: 'capture built commit metadata',
        returnStdout: true
    ).trim()
}

private Integer parseInteger(Object value) {
    def normalized = firstText(value)
    if (!normalized) {
        return null
    }
    return normalized as Integer
}

private boolean parseBoolean(Object value) {
    return firstText(value).toLowerCase() in ['true', '1', 'yes', 'y', 'on']
}

private String firstText(Object... values) {
    for (def value in values) {
        if (value != null && value.toString().trim()) {
            return value.toString().trim()
        }
    }
    return ''
}

private String shellSingleQuote(String value) {
    return "'" + (value ?: '').replace("'", "'\"'\"'") + "'"
}

return this
