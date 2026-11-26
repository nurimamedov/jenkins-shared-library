@groovy.transform.Field
def version = '1.1'

/**
 * Attempts to find a valid JDK installation on the current agent.
 * Checks known paths and performs a dynamic search if needed.
 */
def findJdk(script, String version = '21') {
    def javaHome = null
    def knownPaths = [
        "/usr/lib/jvm/temurin-${version}-jdk",
        "/usr/lib/jvm/java-${version}-openjdk",
        "/usr/lib/jvm/jdk-${version}",
        "/usr/lib/jvm/java-${version}-openjdk-amd64"
    ]
    for (path in knownPaths) {
        if (script.fileExists("${path}/bin/javac")) {
            javaHome = path
            break
        }
    }
    if (!javaHome && script.fileExists('/usr/lib/jvm')) {
        def foundDirs = script.sh(script: "find /usr/lib/jvm -maxdepth 1 -type d -name \"*${version}*\"", returnStdout: true).trim().split('\n')
        for (dir in foundDirs) {
            dir = dir.trim()
            if (dir && script.fileExists("${dir}/bin/javac")) {
                javaHome = dir
                break
            }
        }
    }
    if (!javaHome && script.fileExists('/opt/jenkins/tools/jdks')) {
        def foundDirs = script.sh(script: "find /opt/jenkins/tools/jdks -maxdepth 1 -type d -name \"*${version}*\"", returnStdout: true).trim().split('\n')
        for (dir in foundDirs) {
            dir = dir.trim()
            if (dir && script.fileExists("${dir}/bin/javac")) {
                javaHome = dir
                break
            }
        }
    }
    if (!javaHome) {
        script.error "Auto-discovery failed: Could not find a valid JDK ${version} installation."
    }

    script.echo "Found JDK ${version} at: ${javaHome}"
    return javaHome
}

/**
 * Resolve a JAVA_HOME path for Maven builds.
 *
 * Strategy:
 *   1. Return cached env.TESTS_JDK_HOME if already set (avoids repeated resolution across stages).
 *   2. Read the preferred tool name from the POM via configHelper.getJdk().
 *   3. Try script.tool() to resolve a Jenkins Global Tool installation.
 *   4. Fall back to findJdk() for filesystem discovery.
 *
 * Side effects:
 *   env.TESTS_JDK_HOME  – resolved JAVA_HOME path (cache)
 *   env.TESTS_JDK_TOOL  – tool name as read from POM (for logging / metadata)
 */
def resolve(script, String pomPath = 'pom.xml', String defaultTool = 'jdk-17') {
    def cached = script.env.TESTS_JDK_HOME?.trim()
    if (cached) { return cached }

    def toolName = configHelper.getJdk(script, pomPath, defaultTool)
    script.env.TESTS_JDK_TOOL = toolName
    def majorVersion = (toolName =~ /(\d+)/)[0]?.getAt(1) ?: '17'

    def javaHome
    try {
        javaHome = script.tool(name: toolName, type: 'jdk')
        script.echo "jdkHelper: using Jenkins tool '${toolName}' → ${javaHome}"
    } catch (Exception e) {
        def archiveUrl = configHelper.getJdkArchiveUrl(script, toolName)
        if (archiveUrl) {
            script.echo "jdkHelper: tool '${toolName}' not configured on this agent (${e.message}); installing ${archiveUrl}"
            javaHome = installFromArchive(script, archiveUrl)
        } else {
            script.echo "jdkHelper: tool '${toolName}' not configured on this agent (${e.message}); falling back to filesystem discovery."
            javaHome = findJdk(script, majorVersion)
        }
    }

    script.env.TESTS_JDK_HOME = javaHome
    return javaHome
}

/**
 * Resolves a Jenkins JDK tool. When the tool is not configured on this Jenkins (e.g. jdk-25),
 * installs the archive configured as jdk.archive.<major> from Artifactory into the agent tool
 * cache and exports JAVA_HOME/PATH for the rest of the pipeline.
 *
 * @return [home: JAVA_HOME, tool: name for withMaven(jdk:) — '' when installed from Artifactory,
 *         so withMaven uses the exported JAVA_HOME instead of a tool installation]
 */
def install(script, String toolName) {
    try {
        return [home: script.tool(name: toolName, type: 'jdk'), tool: toolName]
    } catch (Exception e) {
        def archiveUrl = configHelper.getJdkArchiveUrl(script, toolName)
        if (!archiveUrl) {
            throw e
        }
        script.echo "jdkHelper: tool '${toolName}' is not configured (${e.message}); installing ${archiveUrl}"
        def home = installFromArchive(script, archiveUrl)
        script.env.JAVA_HOME = home
        script.env.PATH = "${home}/bin:${script.env.PATH}"
        return [home: home, tool: '']
    }
}

/**
 * Downloads and unpacks a JDK archive once per agent; concurrent builds reuse the same directory.
 * Falls back to ~/.cache/ci-jdks when jdk.install_dir is not writable.
 */
def installFromArchive(script, String archiveUrl) {
    def installDir = configHelper.get(script, 'jdk.install_dir', '/opt/jenkins/tools/jdks')
    def output = ''
    script.withEnv(["JDK_ARCHIVE_URL=${archiveUrl}", "JDK_INSTALL_DIR=${installDir}"]) {
        output = script.sh(returnStdout: true, label: 'Install JDK from Artifactory', script: '''
            set -eu
            dir="$JDK_INSTALL_DIR"
            if ! { mkdir -p "$dir" 2>/dev/null && [ -w "$dir" ]; }; then
                dir="$HOME/.cache/ci-jdks"
                mkdir -p "$dir"
            fi
            name="$(basename "$JDK_ARCHIVE_URL")"
            for ext in .tar.xz .tar.gz .tgz .zip; do name="${name%$ext}"; done
            home="$dir/$name"
            if [ ! -x "$home/bin/java" ]; then
                tmp="$(mktemp -d "$dir/.install-XXXXXX")"
                trap 'rm -rf "$tmp"' EXIT
                curl -sSfL --retry 2 --max-time 900 -o "$tmp/archive" "$JDK_ARCHIVE_URL" >&2
                mkdir "$tmp/unpacked"
                case "$JDK_ARCHIVE_URL" in
                    *.zip) unzip -q "$tmp/archive" -d "$tmp/unpacked" >&2 ;;
                    *) if ! tar -xf "$tmp/archive" -C "$tmp/unpacked" >&2; then
                           # agents without xz: unpack with Python (platform-python is always present on RHEL 8)
                           py="$(command -v python3 || command -v /usr/libexec/platform-python || true)"
                           [ -n "$py" ] || exit 1
                           rm -rf "$tmp/unpacked" && mkdir "$tmp/unpacked"
                           "$py" -c 'import sys, tarfile; tarfile.open(sys.argv[1]).extractall(sys.argv[2])' "$tmp/archive" "$tmp/unpacked" >&2
                       fi ;;
                esac
                top=''
                for d in "$tmp/unpacked"/*/; do top="${d%/}"; break; done
                [ -x "$top/bin/java" ] || { echo "JDK archive $JDK_ARCHIVE_URL has no bin/java" >&2; exit 1; }
                mv -T "$top" "$home" 2>/dev/null || [ -x "$home/bin/java" ]
            fi
            "$home/bin/java" -version >&2
            echo "$home"
        ''')
    }
    def home = output.trim().readLines().last().trim()
    script.echo "jdkHelper: JDK installed at ${home}"
    return home
}
