@groovy.transform.Field
def version = '1.0'

@groovy.transform.Field
private Map configCache = null

/**
 * Loads the CI configuration from config/ci-config.properties
 * Caches the result for the duration of the build
 * 
 * @param script Pipeline context (this)
 * @return Map of configuration key-value pairs
 */
def load(script) {
    if (configCache != null) {
        return configCache
    }
    
    // config/ci-config.properties was moved to resources/ci-config.properties
    // to be accessible via libraryResource mechanism
    def props = [:]
    def content = ""
    
    try {
        // Try loading from library resources (robust for pipelines)
        content = script.libraryResource('ci-config.properties')
        script.echo "Loaded config from library resources"
    } catch (Exception e) {
        script.echo "Could not load from libraryResource: ${e.message}"
        
        // Fallback to file system (for local testing or seed jobs)
        // Check both old and new locations
        def paths = ['resources/ci-config.properties', 'config/ci-config.properties']
        def found = false
        
        for (path in paths) {
            if (script.fileExists(path)) {
                content = script.readFile(file: path, encoding: 'UTF-8')
                script.echo "Loaded config from file: ${path}"
                found = true
                break
            }
        }
        
        if (!found) {
            script.echo "WARNING: Config file not found in resources or filesystem"
            configCache = [:]
            return configCache
        }
    }
    
    content.split('\n').each { line ->
        line = line.trim()
        // Skip empty lines and comments
        if (line && !line.startsWith('#')) {
            def eqIndex = line.indexOf('=')
            if (eqIndex > 0) {
                def key = line.substring(0, eqIndex).trim()
                def value = line.substring(eqIndex + 1).trim()
                props[key] = value
            }
        }
    }
    
    configCache = props
    script.echo "Loaded ${props.size()} config properties"
    return configCache
}

/**
 * Gets a branch default from config
 * Example: branch(this, 'alpha_core') → "develop/1.13.1"
 * 
 * @param script Pipeline context
 * @param name Branch name key (without 'branch.' prefix)
 * @return Branch value or empty string if not found
 */
def branch(script, String name) {
    def config = load(script)
    return config["branch.${name}"] ?: ''
}

/**
 * Gets a repository URL from config
 * Example: repo(this, 'alpha_core') → "https://gitlab.example.com/products/alpha/alpha_core.git"
 */
def repo(script, String name) {
    def config = load(script)
    return config["repo.${name}"] ?: ''
}

/**
 * Gets a credential ID from config
 * Example: credential(this, 'git') → "alpha_tech_user_username_with_password"
 */
def credential(script, String name) {
    def config = load(script)
    return config["credential.${name}"] ?: ''
}

/**
 * Resolves a webhook secret from Jenkins Credentials.
 * The credential id is looked up via credential.webhook.<name> in ci-config.properties.
 */
def getWebhookSecret(script, String name) {
    def credId = load(script)["credential.webhook.${name}"]
    if (!credId) {
        throw new IllegalStateException("No webhook credential configured for ${name}")
    }
    def secret = ''
    script.withCredentials([script.string(credentialsId: credId, variable: 'WEBHOOK_SECRET')]) {
        secret = script.env.WEBHOOK_SECRET
    }
    return secret
}


private String normalizeJdkToolName(def rawValue) {
    def value = rawValue?.toString()?.trim()
    if (!value) {
        return null
    }
    if (value.startsWith('${') && value.endsWith('}')) {
        return null
    }

    if (value.startsWith('jdk-')) {
        return value
    }

    if (value ==~ /^(?:1\.)?\d+(?:[._+-].*)?$/) {
        def major = extractJavaMajorVersion(value)
        return major ? "jdk-${major}" : null
    }

    return value
}

private String extractJavaMajorVersion(def rawValue) {
    def value = rawValue?.toString()?.trim()
    if (!value) {
        return null
    }
    if (value.startsWith('${') && value.endsWith('}')) {
        return null
    }

    def normalized = value
    if (normalized.startsWith('jdk-')) {
        normalized = normalized.substring(4)
    }

    def versionMatcher = normalized =~ /(?:^|[^\d])(?:1\.)?(\d+)(?:$|[^\d].*)/
    if (versionMatcher.find()) {
        return versionMatcher.group(1)
    }

    return null
}

private String resolveJdkToolNameForMajor(script, def rawValue) {
    def major = extractJavaMajorVersion(rawValue)
    if (!major) {
        return null
    }

    def config = load(script)
    def configuredTool = normalizeJdkToolName(config["jdk.tool.${major}"])
    return configuredTool ?: "jdk-${major}"
}

private String inferLegacyJdkMajorVersion(def productVersionRaw) {
    def productVersion = productVersionRaw?.toString()?.replaceAll(/-SNAPSHOT$/, '')?.trim()
    if (!productVersion) {
        return null
    }
    if (productVersion ==~ /^1\.(10|11)\..*$/) {
        return '17'
    }
    return null
}

private def getPomPropertyValue(def props, String key) {
    if (props == null || !key) {
        return null
    }

    try {
        if (props instanceof Map) {
            return props[key]
        }

        if (props.metaClass?.respondsTo(props, 'getProperty', String)) {
            def value = props.getProperty(key)
            if (value != null) {
                return value
            }
        }

        return props[key]
    } catch (Exception e) {
        return null
    }
}

private Map extractPomJavaVersion(def pom) {
    def props = pom?.properties
    if (props == null) {
        return null
    }

    def candidates = [
        [property: 'java-version', value: getPomPropertyValue(props, 'java-version')],
        [property: 'maven.compiler.release', value: getPomPropertyValue(props, 'maven.compiler.release')],
        [property: 'maven.compiler.target', value: getPomPropertyValue(props, 'maven.compiler.target')],
        [property: 'maven.compiler.source', value: getPomPropertyValue(props, 'maven.compiler.source')],
        [property: 'java.version', value: getPomPropertyValue(props, 'java.version')]
    ]

    for (candidate in candidates) {
        if (extractJavaMajorVersion(candidate.value)) {
            return candidate
        }
    }

    return null
}

private String parentDirOf(String path) {
    def normalized = path?.replace('\\', '/')
    def idx = normalized ? normalized.lastIndexOf('/') : -1
    return idx > 0 ? normalized.substring(0, idx) : (idx == 0 ? '/' : '.')
}

private String pomGroupId(def pom) {
    return pom?.groupId ?: pom?.parent?.groupId
}

private Map readLocalParentPom(script, def parent, String childDir) {
    def relativePath = parent.relativePath == null ? '../pom.xml' : parent.relativePath?.toString()?.trim()
    if (!relativePath) {
        return null
    }
    def candidate = "${childDir}/${relativePath}".toString()
    if (!candidate.endsWith('.xml')) {
        candidate = "${candidate}/pom.xml".toString()
    }
    if (!script.fileExists(candidate)) {
        return null
    }
    def pom = script.readMavenPom(file: candidate)
    if (pom?.artifactId != parent.artifactId || pomGroupId(pom) != parent.groupId) {
        return null
    }
    return [pom: pom, path: candidate, location: candidate]
}

private Map readRemoteParentPom(script, def parent) {
    def groupId = parent.groupId?.toString()
    def artifactId = parent.artifactId?.toString()
    def version = parent.version?.toString()
    if (!groupId || !artifactId || !version || version.contains('${')) {
        return null
    }

    def config = load(script)
    def baseUrl = (config['artifactory.url'] ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def mavenRepo = config['artifactory.maven_repo'] ?: 'maven'
    def credId = config['credential.artifactory']
    def url = "${baseUrl}/${mavenRepo}/${groupId.replace('.', '/')}/${artifactId}/${version}/${artifactId}-${version}.pom".toString()
    def target = "${script.pwd(tmp: true)}/jdk-parent-poms/${groupId}-${artifactId}-${version}.pom".toString()

    def status
    script.withEnv(["JDK_PARENT_POM_URL=${url}", "JDK_PARENT_POM_FILE=${target}"]) {
        def fetch = 'mkdir -p "$(dirname "$JDK_PARENT_POM_FILE")" && curl -sSfL --retry 2 --max-time 60 -o "$JDK_PARENT_POM_FILE"'
        if (credId) {
            script.withCredentials([script.usernamePassword(credentialsId: credId, usernameVariable: 'JDK_PARENT_POM_USER', passwordVariable: 'JDK_PARENT_POM_PASS')]) {
                status = script.sh(returnStatus: true, label: 'Fetch parent pom for JDK detection',
                    script: fetch + ' -u "$JDK_PARENT_POM_USER:$JDK_PARENT_POM_PASS" "$JDK_PARENT_POM_URL"')
            }
        } else {
            status = script.sh(returnStatus: true, label: 'Fetch parent pom for JDK detection',
                script: fetch + ' "$JDK_PARENT_POM_URL"')
        }
    }
    if (status != 0) {
        script.echo "Could not download parent pom ${groupId}:${artifactId}:${version} from ${url} (exit ${status})"
        return null
    }
    return [pom: script.readMavenPom(file: target), path: target, location: "${groupId}:${artifactId}:${version}".toString()]
}

/**
 * Walks the <parent> chain (local relativePath first, then Artifactory) and returns the first
 * Java version property found. Products such as beta_core declare java-version only in an
 * external parent pom (com.example.common.common:parent), so the root pom alone is not enough.
 */
private Map extractParentPomJavaVersion(script, def pom, String pomPath) {
    def parent = pom?.parent
    def childDir = parentDirOf(pomPath)
    int depth = 0
    while (parent && depth < 5) {
        depth++
        def parentPom = readLocalParentPom(script, parent, childDir) ?: readRemoteParentPom(script, parent)
        if (!parentPom) {
            return null
        }
        def pomJava = extractPomJavaVersion(parentPom.pom)
        if (pomJava) {
            return pomJava + [location: parentPom.location]
        }
        parent = parentPom.pom?.parent
        childDir = parentDirOf(parentPom.path)
    }
    return null
}

def getJdkInfo(script, String pomPath = 'pom.xml') {
    if (pomPath && script.fileExists(pomPath)) {
        try {
            def pom = script.readMavenPom(file: pomPath)
            def legacyMajor = inferLegacyJdkMajorVersion(pom.version)
            if (legacyMajor) {
                return [
                    major : legacyMajor,
                    tool  : resolveJdkToolNameForMajor(script, legacyMajor),
                    source: "legacy pom version ${pom.version}"
                ]
            }

            def pomJava = extractPomJavaVersion(pom)
            if (pomJava) {
                def major = extractJavaMajorVersion(pomJava.value)
                return [
                    major : major,
                    tool  : resolveJdkToolNameForMajor(script, major),
                    source: "pom property ${pomJava.property}=${pomJava.value} (${pomPath})"
                ]
            }

            def parentJava = extractParentPomJavaVersion(script, pom, pomPath)
            if (parentJava) {
                def major = extractJavaMajorVersion(parentJava.value)
                return [
                    major : major,
                    tool  : resolveJdkToolNameForMajor(script, major),
                    source: "parent pom property ${parentJava.property}=${parentJava.value} (${parentJava.location})"
                ]
            }

            script.echo "pom.xml at ${pomPath} does not define a supported Java version property; falling back to CI config"
        } catch (Exception e) {
            script.echo "Could not resolve JDK from pom ${pomPath}: ${e.message}"
        }
    }

    def config = load(script)
    def configuredDefault = config['jdk.default'] ?: config['jdk']
    def configuredTool = normalizeJdkToolName(configuredDefault)
    if (configuredTool) {
        return [
            major : extractJavaMajorVersion(configuredTool),
            tool  : configuredTool,
            source: "ci config ${config['jdk.default'] ? 'jdk.default' : 'jdk'}=${configuredDefault}"
        ]
    }

    return [
        major : '21',
        tool  : resolveJdkToolNameForMajor(script, '21') ?: 'jdk-21',
        source: 'hard fallback'
    ]
}

private boolean isResolvedFromFallbackSource(def source) {
    def normalized = source?.toString()?.trim()
    return normalized == 'hard fallback' || normalized?.startsWith('ci config ')
}

/**
 * Gets the JDK tool name, with fallback logic:
 * 1. Infer legacy branches (1.10.x/1.11.x) from pom.xml version
 * 2. Try pom.xml java-version property, then the same property in the <parent> chain
 * 3. Fallback to config file jdk
 * 4. Final fallback to jdk-21
 * 
 * @param script Pipeline context
 * @param pomPath Optional path to pom.xml (default: 'pom.xml')
 * @return JDK tool name (e.g., "jdk-21")
 */
@Deprecated  // prefer getJdkInfo(); kept for call sites that still pass a fallback tool
def getJdk(script, String pomPath = 'pom.xml', String fallbackTool = null) {
    def jdkInfo = getJdkInfo(script, pomPath)
    def resolvedTool = jdkInfo.tool
    def normalizedFallbackTool = normalizeJdkToolName(fallbackTool)

    if (normalizedFallbackTool && isResolvedFromFallbackSource(jdkInfo.source)) {
        script.echo "JDK for ${pomPath} is not declared in pom; using explicit fallback tool ${normalizedFallbackTool} instead of ${resolvedTool}"
        resolvedTool = normalizedFallbackTool
    }

    script.echo "Resolved JDK tool ${resolvedTool} (java ${jdkInfo.major ?: 'unknown'}) from ${jdkInfo.source}"
    return resolvedTool
}

/**
 * Artifactory URL of the JDK archive for a tool name (jdk.archive.<major> in ci-config).
 * Used when the Jenkins JDK tool itself is not configured; null when no archive is configured.
 */
def getJdkArchiveUrl(script, String toolName) {
    def major = extractJavaMajorVersion(toolName)
    def archive = major ? load(script)["jdk.archive.${major}"]?.toString()?.trim() : null
    if (!archive) {
        return null
    }
    if (archive ==~ /^https?:\/\/.*/) {
        return archive
    }
    return "${getArtifactoryUrl(script).replaceAll('/+$', '')}/${archive.replaceAll('^/+', '')}".toString()
}

/**
 * Gets the Maven tool name from config
 */
def getMaven(script) {
    def config = load(script)
    return config['maven'] ?: 'maven-3.9.9'
}

/**
 * Gets the Allure tool name from config
 */
def getAllure(script) {
    def config = load(script)
    return config['allure'] ?: 'allure-2.26.0'
}

/**
 * Gets Maven settings config ID
 */
def getMavenSettings(script) {
    def config = load(script)
    return config['maven.settings'] ?: 'alpha_global_mvn_settings'
}

/**
 * Gets product metadata
 * Example: product(this, 'alpha', 'name') → "ALPHA"
 */
def product(script, String productName, String property) {
    def config = load(script)
    return config["product.${productName}.${property}"] ?: ''
}

/**
 * Gets Artifactory URL
 */
def getArtifactoryUrl(script) {
    def config = load(script)
    return config['artifactory.url'] ?: 'https://artifactory.example.com/artifactory'
}

/**
 * Gets Docker registry URL
 * @param type 'dev' or 'release'
 */
def getDockerRegistry(script, String type = 'dev') {
    def config = load(script)
    return config["artifactory.docker_${type}"] ?: "docker-${type}-local.example.com"
}

/**
 * Gets Mattermost main webhook credential
 */
def getMattermostCredential(script) {
    def config = load(script)
    return config['credential.mattermost.main'] ?: config['credential.mattermost'] ?: ''
}

/**
 * Gets Mattermost QA webhook credential
 */
def getMattermostQaCredential(script) {
    def config = load(script)
    return config['credential.mattermost.qa'] ?: getMattermostCredential(script)
}

/**
 * Gets Mattermost main channel
 */
def getMattermostMainChannel(script) {
    def config = load(script)
    return config['mattermost.channel'] ?: 'ci-alerts'
}

/**
 * Gets Mattermost channel
 */
def getMattermostChannel(script) {
    return getMattermostMainChannel(script)
}

/**
 * Gets Mattermost QA channel
 */
def getMattermostQaChannel(script) {
    def config = load(script)
    return config['mattermost.channel.qa'] ?: 'qa-alerts'
}

/**
 * Gets mock stand configuration
 */
def getMockstandConfig(script) {
    def config = load(script)
    return [
        domain: config['mockstand.domain'] ?: 'beta.cloud.example.com',
        lifespan: config['mockstand.default_lifespan'] ?: '24',
        flavor: config['mockstand.default_flavor'] ?: 'w.c4m24d60sw1',
        volume: config['mockstand.default_volume'] ?: '10'
    ]
}

/**
 * Gets integration stand pool configuration.
 */
def getIntegrationStandPoolConfig(script) {
    def config = load(script)
    def mockstand = getMockstandConfig(script)

    return [
        domain       : mockstand.domain,
        lifespan     : mockstand.lifespan,
        flavor       : config['mockstand.integration.flavor'] ?: mockstand.flavor,
        volume       : mockstand.volume,
        servicePrefix: config['mockstand.integration.service_prefix'] ?: 'itests',
        slot1        : [
            cnameShort: config['mockstand.integration.slot1.cname_short'] ?: 'itests-slot1'
        ],
        slot2        : [
            cnameShort: config['mockstand.integration.slot2.cname_short'] ?: 'itests-slot2'
        ]
    ]
}

/**
 * Gets warm VM pool configuration.
 */
def getWarmStandPoolConfig(script) {
    def config = load(script)
    def mockstand = getMockstandConfig(script)

    return [
        enabled      : parseBoolean(config['mockstand.warm_pool.enabled'], false),
        claimEnabled : parseBoolean(config['mockstand.warm_pool.claim_enabled'], true),
        targetSize   : parsePositiveInt(config['mockstand.warm_pool.target_size'], 0),
        autoSize     : parseBoolean(config['mockstand.warm_pool.auto_size'], true),
        reserveSlots : parsePositiveInt(config['mockstand.warm_pool.reserve_slots'], 1),
        maxSize      : parsePositiveInt(config['mockstand.warm_pool.max_size'], 6),
        domain       : config['mockstand.warm_pool.domain'] ?: mockstand.domain,
        cnamePrefix  : config['mockstand.warm_pool.cname_prefix'] ?: 'alpha-warm-pool',
        servicePrefix: config['mockstand.warm_pool.service_prefix'] ?: 'warm-pool',
        purpose      : config['mockstand.warm_pool.purpose'] ?: 'warm-pool',
        lifespan     : config['mockstand.warm_pool.lifespan'] ?: mockstand.lifespan,
        flavor       : config['mockstand.warm_pool.flavor'] ?: mockstand.flavor,
        volume       : config['mockstand.warm_pool.volume'] ?: mockstand.volume,
        imageName    : config['mockstand.warm_pool.image_name'] ?: config['vm.image_name'] ?: 'rhel-server-7-x86_64-kvm',
        maxOwnedLinuxVms: parsePositiveInt(config['mockstand.warm_pool.max_owned_linux_vms'], 0),
        capacity     : [
            availableVcpus   : parsePositiveInt(config['mockstand.warm_pool.capacity.available_vcpus'], 0),
            availableRamGb   : parsePositiveInt(config['mockstand.warm_pool.capacity.available_ram_gb'], 0),
            availableVolumeGb: parsePositiveInt(config['mockstand.warm_pool.capacity.available_volume_gb'], 0)
        ],
        readiness    : [
            enabled      : parseBoolean(config['mockstand.warm_pool.readiness.enabled'], false),
            sshCredential: config['mockstand.warm_pool.readiness.ssh_credential'] ?: 'alpha_tech_user_username_with_password',
            command      : config['mockstand.warm_pool.readiness.command'] ?: 'docker --version >/dev/null && docker ps >/dev/null',
            retries      : parsePositiveInt(config['mockstand.warm_pool.readiness.retries'], 6),
            delaySec     : parsePositiveInt(config['mockstand.warm_pool.readiness.delay_sec'], 20)
        ]
    ]
}

/**
 * Active product TRAINS. A "train" = a long-lived develop/1.X.Y branch
 * (the version floats within it). Empty `trains.active` ⇒ returns [:] ⇒ feature OFF (no behavior change).
 * Config (resources/ci-config.properties), per-train keys use a sanitized id (maint-1.13 -> maint_1_13):
 *   trains.active=maint-1.13,dev-1.14
 *   train.<id>.alpha_core_branch / .beta_core_branch / .ci_ref / .warm_pool_size / .refresh_cron / .golden_image(optional)
 * Returns: [ '<train>': <getTrain map>, ... ] preserving listed order.
 */
def getActiveTrains(script) {
    def config = load(script)
    def raw = (config['trains.active'] ?: '').toString().trim()
    def result = [:]
    if (!raw) { return result }
    raw.split(',').each { entry ->
        def train = entry?.toString()?.trim()
        if (train) { result[train] = getTrain(script, train) }
    }
    return result
}

/** Resolve one train's config. ciRef defaults to 'develop'; golden_image falls back to vm.image_name. */
def getTrain(script, String train) {
    def config = load(script)
    def k = sanitizeTrainKey(train)
    return [
        train        : train,
        alphaCoreBranch: config["train.${k}.alpha_core_branch"] ?: '',
        betaCoreBranch: config["train.${k}.beta_core_branch"] ?: '',
        ciRef        : config["train.${k}.ci_ref"] ?: 'develop',
        warmPoolSize : parsePositiveInt(config["train.${k}.warm_pool_size"], 0),
        refreshCron  : config["train.${k}.refresh_cron"] ?: '',
        goldenImage  : config["train.${k}.golden_image"] ?: config['vm.image_name'] ?: ''
    ]
}

/** Property-key-safe train id: non-alphanumerics -> '_', collapsed (maint-1.13 -> maint_1_13). */
static String sanitizeTrainKey(String train) {
    return (train ?: '').trim().replaceAll('[^A-Za-z0-9]', '_').replaceAll('_+', '_')
}

static boolean parseBoolean(value, boolean defaultValue = false) {
    if (value == null) {
        return defaultValue
    }
    def normalized = value.toString().trim().toLowerCase()
    if (!normalized) {
        return defaultValue
    }
    return normalized in ['true', '1', 'yes', 'y', 'on']
}

static int parsePositiveInt(value, int defaultValue = 0) {
    try {
        def parsed = value?.toString()?.trim() ? value.toString().trim().toInteger() : defaultValue
        return Math.max(parsed, 0)
    } catch (Exception ignored) {
        return defaultValue
    }
}

/**
 * Gets any config value by full key
 * Example: get(this, 'branch.alpha_core')
 */
def get(script, String key, String defaultValue = '') {
    def config = load(script)
    return config[key] ?: defaultValue
}

/**
 * Clears the config cache (useful for testing)
 */
def clearCache() {
    configCache = null
}

return this
