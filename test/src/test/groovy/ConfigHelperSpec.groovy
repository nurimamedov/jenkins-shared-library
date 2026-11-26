import com.lesfurets.jenkins.unit.BasePipelineTest
import spock.lang.Specification
import spock.lang.Unroll

class ConfigHelperSpec extends Specification {

    def helper = new configHelper()
    def script = [:]

    def setup() {
        // Clear cache before each test
        helper.clearCache()
        
        // Mock script with minimal required methods
        script = [
            echo: { String msg -> println "ECHO: ${msg}" },
            libraryResource: { String name ->
                if (name == 'ci-config.properties') {
                    // Load from test resources
                    def resource = getClass().classLoader.getResourceAsStream('ci-config.properties')
                    if (resource) {
                        return resource.text
                    }
                    throw new Exception("Test resource not found: ${name}")
                }
                throw new Exception("Unknown resource: ${name}")
            },
            fileExists: { String path -> false },
            readFile: { Map args -> '' },
            readMavenPom: { Map args -> [:] }
        ]
    }

    // ============================================================
    // load() and caching
    // ============================================================
    def "load reads properties from libraryResource and caches them"() {
        when:
        def config1 = helper.load(script)
        def config2 = helper.load(script)

        then:
        config1 != null
        config1.size() > 0
        config1['jdk'] == 'jdk-21'
        config1['maven'] == 'maven-3.9.9'
        // Second call should return same cached map
        config1.is(config2)
    }

    def "load falls back to empty map when libraryResource fails and no file exists"() {
        given:
        def failingScript = [
            echo: { String msg -> println "ECHO: ${msg}" },
            libraryResource: { String name -> throw new Exception("Not found") },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def config = helper.load(failingScript)

        then:
        config != null
        config.size() == 0
    }

    // ============================================================
    // get(script, key, defaultValue)
    // ============================================================
    @Unroll
    def "get returns '#expected' for key='#key' with default='#defaultValue'"() {
        when:
        def result = helper.get(script, key, defaultValue)

        then:
        result == expected

        where:
        key              | defaultValue    | expected
        'jdk'            | ''              | 'jdk-21'
        'nonexistent'    | 'fallback'      | 'fallback'
        'nonexistent'    | ''              | ''
        'maven'          | 'maven-3.6.3'   | 'maven-3.9.9'
    }

    // ============================================================
    // credential(script, name)
    // ============================================================
    def "credential returns configured value for existing key"() {
        when:
        def result = helper.credential(script, 'git')

        then:
        result == 'alpha_tech_user_username_with_password'
    }

    def "credential returns empty string for missing key"() {
        when:
        def result = helper.credential(script, 'nonexistent')

        then:
        result == ''
    }

    // ============================================================
    // branch(script, name)
    // ============================================================
    def "branch returns configured branch for existing key"() {
        when:
        def result = helper.branch(script, 'alpha_core')

        then:
        result == 'develop/1.13.1'
    }

    def "branch returns empty string for missing key"() {
        when:
        def result = helper.branch(script, 'nonexistent')

        then:
        result == ''
    }

    // ============================================================
    // repo(script, name)
    // ============================================================
    def "repo returns configured URL for existing key"() {
        when:
        def result = helper.repo(script, 'alpha_core')

        then:
        result == 'https://gitlab.example.com/products/alpha/alpha_core.git'
    }

    def "repo returns empty string for missing key"() {
        when:
        def result = helper.repo(script, 'nonexistent')

        then:
        result == ''
    }

    // ============================================================
    // getMaven(script)
    // ============================================================
    def "getMaven returns configured maven tool"() {
        when:
        def result = helper.getMaven(script)

        then:
        result == 'maven-3.9.9'
    }

    def "getMaven returns fallback when config is empty"() {
        given:
        def emptyScript = [
            echo: { String msg -> },
            libraryResource: { String name -> '' },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def result = helper.getMaven(emptyScript)

        then:
        result == 'maven-3.9.9'
    }

    // ============================================================
    // getAllure(script)
    // ============================================================
    def "getAllure returns configured allure tool"() {
        when:
        def result = helper.getAllure(script)

        then:
        result == 'allure-2.26.0'
    }

    // ============================================================
    // product(script, productName, property)
    // ============================================================
    def "product returns configured product metadata"() {
        when:
        def result = helper.product(script, 'alpha', 'name')

        then:
        result == 'ALPHA'
    }

    def "product returns empty string for missing property"() {
        when:
        def result = helper.product(script, 'alpha', 'nonexistent')

        then:
        result == ''
    }

    // ============================================================
    // getArtifactoryUrl(script)
    // ============================================================
    def "getArtifactoryUrl returns configured URL"() {
        when:
        def result = helper.getArtifactoryUrl(script)

        then:
        result == 'https://artifactory.example.com/artifactory'
    }

    // ============================================================
    // getDockerRegistry(script, type)
    // ============================================================
    def "getDockerRegistry returns dev registry by default"() {
        when:
        def result = helper.getDockerRegistry(script)

        then:
        result == 'docker-dev-local.example.com'
    }

    def "getDockerRegistry returns release registry when requested"() {
        when:
        def result = helper.getDockerRegistry(script, 'release')

        then:
        result == 'docker-release-local.example.com'
    }

    // ============================================================
    // getMattermostCredential / getMattermostQaCredential
    // ============================================================
    def "getMattermostCredential returns main credential"() {
        when:
        def result = helper.getMattermostCredential(script)

        then:
        result == 'mattermost_alpha_mr_dm_webhook'
    }

    def "getMattermostQaCredential returns QA credential"() {
        when:
        def result = helper.getMattermostQaCredential(script)

        then:
        result == 'mattermost_webhook_url'
    }

    // ============================================================
    // getMattermostChannel / getMattermostMainChannel
    // ============================================================
    def "getMattermostMainChannel returns configured channel"() {
        when:
        def result = helper.getMattermostMainChannel(script)

        then:
        result == 'ci-alerts'
    }

    def "getMattermostChannel delegates to main channel"() {
        when:
        def result = helper.getMattermostChannel(script)

        then:
        result == 'ci-alerts'
    }

    def "getMattermostQaChannel returns QA channel"() {
        when:
        def result = helper.getMattermostQaChannel(script)

        then:
        result == 'qa-alerts'
    }

    // ============================================================
    // getMockstandConfig(script)
    // ============================================================
    def "getMockstandConfig returns structured config"() {
        when:
        def result = helper.getMockstandConfig(script)

        then:
        result.domain == 'beta.cloud.example.com'
        result.lifespan == '24'
        result.flavor == 'w.c4m24d60sw1'
        result.volume == '10'
    }

    // ============================================================
    // getMavenSettings(script)
    // ============================================================
    def "getMavenSettings returns configured settings ID"() {
        when:
        def result = helper.getMavenSettings(script)

        then:
        result == 'alpha_global_mvn_settings'
    }

    // ============================================================
    // getJdkInfo(script, pomPath) — hard fallback path
    // ============================================================
    def "getJdkInfo returns hard fallback when pom missing and no config"() {
        given:
        def emptyScript = [
            echo: { String msg -> },
            libraryResource: { String name -> '' },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def result = helper.getJdkInfo(emptyScript, 'pom.xml')

        then:
        result.major == '21'
        result.tool == 'jdk-21'
        result.source == 'hard fallback'
    }

    def "getJdkInfo returns ci config jdk when pom missing"() {
        given:
        def noPomScript = [
            echo: { String msg -> },
            libraryResource: { String name ->
                'jdk=jdk-17\njdk.tool.17=jdk-17'
            },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def result = helper.getJdkInfo(noPomScript, 'pom.xml')

        then:
        result.major == '17'
        result.tool == 'jdk-17'
        result.source.startsWith('ci config')
    }

    // ============================================================
    // getJdkInfo(script, pomPath) — java-version inherited from <parent>
    // ============================================================
    def "getJdkInfo reads java-version 25 from parent pom in Artifactory"() {
        given:
        def shCommands = []
        def rootPom = [
            version: '1.19.0.9135-SNAPSHOT',
            parent: [groupId: 'com.example.common.common', artifactId: 'parent', version: '2.1.3.9135-SNAPSHOT', relativePath: '../pom.xml'],
            properties: [:]
        ]
        def commonParentPom = [
            groupId: 'com.example.common.common', artifactId: 'parent', version: '2.1.3.9135-SNAPSHOT',
            properties: ['java-version': '25', 'maven.compiler.release': '${java-version}']
        ]
        def parentScript = script + [
            fileExists: { String path -> path == 'pom.xml' },
            readMavenPom: { Map args -> args.file == 'pom.xml' ? rootPom : commonParentPom },
            pwd: { Map args -> '/ws@tmp' },
            withEnv: { List env, Closure body -> shCommands << env; body() },
            usernamePassword: { Map args -> args },
            withCredentials: { List creds, Closure body -> body() },
            sh: { Map args -> shCommands << args.script; 0 }
        ]

        when:
        def result = helper.getJdkInfo(parentScript, 'pom.xml')

        then:
        result.major == '25'
        result.tool == 'jdk-25'
        result.source == 'parent pom property java-version=25 (com.example.common.common:parent:2.1.3.9135-SNAPSHOT)'
        shCommands[0]*.toString().contains('JDK_PARENT_POM_URL=https://artifactory.example.com/artifactory/maven/com/example/common/common/parent/2.1.3.9135-SNAPSHOT/parent-2.1.3.9135-SNAPSHOT.pom')
    }

    def "getJdkInfo reads java-version from local parent pom via relativePath"() {
        given:
        def modulePom = [
            version: '1.19.0',
            parent: [groupId: 'com.example.beta', artifactId: 'beta-parent', version: '1.19.0', relativePath: '../pom.xml'],
            properties: [:]
        ]
        def localParentPom = [groupId: 'com.example.beta', artifactId: 'beta-parent', properties: ['maven.compiler.release': '21']]
        def localScript = script + [
            fileExists: { String path -> path in ['module/pom.xml', 'module/../pom.xml'] },
            readMavenPom: { Map args -> args.file == 'module/pom.xml' ? modulePom : localParentPom },
            sh: { Map args -> throw new IllegalStateException('remote fetch must not run') }
        ]

        when:
        def result = helper.getJdkInfo(localScript, 'module/pom.xml')

        then:
        result.major == '21'
        result.tool == 'jdk-21'
        result.source == 'parent pom property maven.compiler.release=21 (module/../pom.xml)'
    }

    def "getJdkInfo falls back to ci config when parent pom cannot be downloaded"() {
        given:
        def rootPom = [
            version: '1.19.0',
            parent: [groupId: 'com.example.common.common', artifactId: 'parent', version: '2.1.3'],
            properties: [:]
        ]
        def failingScript = script + [
            fileExists: { String path -> path == 'pom.xml' },
            readMavenPom: { Map args -> rootPom },
            pwd: { Map args -> '/ws@tmp' },
            withEnv: { List env, Closure body -> body() },
            usernamePassword: { Map args -> args },
            withCredentials: { List creds, Closure body -> body() },
            sh: { Map args -> 22 }
        ]

        when:
        def result = helper.getJdkInfo(failingScript, 'pom.xml')

        then:
        result.tool == 'jdk-21'
        result.source.startsWith('ci config')
    }

    // ============================================================
    // getJdkArchiveUrl(script, toolName)
    // ============================================================
    def "getJdkArchiveUrl resolves jdk.archive.25 against artifactory.url"() {
        expect:
        helper.getJdkArchiveUrl(script, 'jdk-25') ==
            'https://artifactory.example.com/artifactory/generic-local/Jenkins/global-tools/java/java-25-openjdk-25.0.4.1.1-1.0.portable.jdk.x86_64.tar.xz'
    }

    def "getJdkArchiveUrl returns null when no archive is configured for the major"() {
        expect:
        helper.getJdkArchiveUrl(script, 'jdk-17') == null
    }

    // ============================================================
    // getJdk(script, pomPath, fallbackTool) — deprecated wrapper
    // ============================================================
    def "getJdk returns tool from getJdkInfo when no explicit fallback"() {
        given:
        def noPomScript = [
            echo: { String msg -> },
            libraryResource: { String name -> 'jdk=jdk-11\njdk.tool.11=jdk-11' },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def result = helper.getJdk(noPomScript, 'pom.xml')

        then:
        result == 'jdk-11'
    }

    def "getJdk uses explicit fallback when source is fallback"() {
        given:
        def noPomScript = [
            echo: { String msg -> },
            libraryResource: { String name -> 'jdk=jdk-11\njdk.tool.11=jdk-11' },
            fileExists: { String path -> false },
            readFile: { Map args -> '' }
        ]
        helper.clearCache()

        when:
        def result = helper.getJdk(noPomScript, 'pom.xml', 'jdk-8')

        then:
        result == 'jdk-8'
    }

    // ============================================================
    // getIntegrationStandPoolConfig(script)
    // ============================================================
    def "getIntegrationStandPoolConfig returns structured pool config"() {
        when:
        def result = helper.getIntegrationStandPoolConfig(script)

        then:
        result.domain == 'beta.cloud.example.com'
        result.lifespan == '24'
        result.servicePrefix == 'itests'
        result.slot1.cnameShort == 'alpha-itests-slot1'
        result.slot2.cnameShort == 'alpha-itests-slot2'
    }

    // ============================================================
    // getWarmStandPoolConfig(script)
    // ============================================================
    def "getWarmStandPoolConfig returns structured warm pool config"() {
        when:
        def result = helper.getWarmStandPoolConfig(script)

        then:
        result.enabled
        result.claimEnabled
        result.targetSize == 2
        result.autoSize
        result.reserveSlots == 1
        result.maxSize == 6
        result.domain == 'beta.cloud.example.com'
        result.cnamePrefix == 'alpha-warm-pool'
        result.servicePrefix == 'warm-pool'
        result.purpose == 'warm-pool'
        result.imageName == 'ALPHA_1.0.17'
        result.maxOwnedLinuxVms == 10
        result.capacity.availableVcpus == 80
        result.capacity.availableRamGb == 168
        result.capacity.availableVolumeGb == 1938
        result.flavor == 'w.c2m16d60sw4'
        result.readiness.enabled
        result.readiness.command == 'docker --version >/dev/null && docker ps >/dev/null'
        result.readiness.retries == 3
        result.readiness.delaySec == 5
    }

    def "parsePositiveInt never returns negative values"() {
        expect:
        helper.parsePositiveInt('-5', 3) == 0
        helper.parsePositiveInt('bad', 3) == 3
        helper.parsePositiveInt('7', 3) == 7
    }

    // ============================================================
    // clearCache()
    // ============================================================
    def "clearCache resets internal state"() {
        given:
        def config1 = helper.load(script)

        when:
        helper.clearCache()
        def config2 = helper.load(script)

        then:
        !config1.is(config2)
        config1 == config2
    }

    // ============================================================
    // getActiveTrains / getTrain / sanitizeTrainKey
    // ============================================================
    private def trainScript(String props) {
        return [
            echo           : { String msg -> },
            libraryResource: { String name -> props },
            fileExists     : { String path -> false },
            readFile       : { Map args -> '' }
        ]
    }

    def "getActiveTrains returns empty map when trains.active is blank or missing"() {
        given:
        helper.clearCache()

        when:
        def blank = helper.getActiveTrains(trainScript("trains.active=\n"))
        helper.clearCache()
        def missing = helper.getActiveTrains(trainScript("jdk=jdk-21\n"))

        then:
        blank == [:]
        missing == [:]
    }

    def "getActiveTrains parses listed trains and getTrain resolves per-train fields with sanitized keys"() {
        given:
        helper.clearCache()
        def props = '''trains.active=maint-1.13, dev-1.14
train.maint_1_13.alpha_core_branch=develop/1.13.1
train.maint_1_13.beta_core_branch=develop/1.13.1
train.maint_1_13.ci_ref=develop/1.13.1
train.maint_1_13.warm_pool_size=2
train.maint_1_13.refresh_cron=H H/6 * * *
train.dev_1_14.alpha_core_branch=develop/1.14.0
train.dev_1_14.ci_ref=develop/1.14.0
train.dev_1_14.warm_pool_size=4
'''
        when:
        def trains = helper.getActiveTrains(trainScript(props))

        then:
        trains.keySet() == ['maint-1.13', 'dev-1.14'] as Set
        trains['maint-1.13'].alphaCoreBranch == 'develop/1.13.1'
        trains['maint-1.13'].betaCoreBranch == 'develop/1.13.1'
        trains['maint-1.13'].ciRef == 'develop/1.13.1'
        trains['maint-1.13'].warmPoolSize == 2
        trains['maint-1.13'].refreshCron == 'H H/6 * * *'
        trains['dev-1.14'].ciRef == 'develop/1.14.0'
        trains['dev-1.14'].warmPoolSize == 4
    }

    def "getTrain defaults ciRef to develop and warmPoolSize to 0 when keys absent"() {
        given:
        helper.clearCache()

        when:
        def t = helper.getTrain(trainScript("trains.active=x\n"), 'x')

        then:
        t.ciRef == 'develop'
        t.warmPoolSize == 0
        t.alphaCoreBranch == ''
        t.refreshCron == ''
    }

    @Unroll
    def "sanitizeTrainKey('#raw') == '#expected'"() {
        expect:
        helper.sanitizeTrainKey(raw) == expected

        where:
        raw           | expected
        'maint-1.13'  | 'maint_1_13'
        'dev/1.14.0'  | 'dev_1_14_0'
        'a--b..c'     | 'a_b_c'
        null          | ''
    }
}
