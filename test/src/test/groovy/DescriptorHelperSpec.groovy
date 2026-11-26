import spock.lang.Specification

class DescriptorHelperSpec extends Specification {

    def helper = new descriptorHelper()

    private static final String DESC = '''
    {
      "schemaVersion": 1,
      "lines": {
        "ALPHA": { "coreRepo": "alpha.git", "defaultBranch": "develop", "webhookSecretRefs": { "mr": "alpha_webhook_secret_main" } },
        "BETA": { "coreRepo": "beta.git", "defaultBranch": "develop" }
      },
      "trains": { "active": ["maint-1.13"], "defs": {
        "maint-1.13": { "alphaCoreBranch": "develop/1.13.1", "ciRef": "develop/1.13.1", "warmPoolSize": 2 },
        "dev-1.14":   { "alphaCoreBranch": "develop/1.14.0", "ciRef": "develop/1.14.0", "warmPoolSize": 4 }
      } },
      "jobModel": [
        { "canonical": "Build_Full", "scriptPath": "build_develop_release/build_deploy_develop_release.groovy", "roles": ["alias"] },
        { "canonical": "Create_MockStand", "alias": null, "scriptPath": "x", "roles": [] },
        { "canonical": "Environment/common_install_ALPHA_BETA", "alias": "Create_MockStand", "scriptPath": "cloud/common_install_ALPHA_BETA.groovy", "roles": ["alias"] },
        { "canonical": "Publish/ssomockserviceToArtifactory", "scriptPath": "publishToArtifactory/ssomockserviceToArtifactory.groovy", "roles": ["util"], "lines": ["ALPHA"] },
        { "canonical": "docker/buildBaseImage", "scriptPath": "docker/buildBaseImage.groovy", "roles": ["util"], "lines": ["BETA"] },
        { "canonical": "Tests/get_latest_core_commit", "scriptPath": "util/getLastCommit.groovy", "roles": ["util"], "copyArtifactPermission": "*" },
        { "canonical": "nightly", "scriptPath": "build_develop_release/nightly.groovy", "roles": ["alias"], "trigger": "cron:0 0 * * *", "new": true }
      ]
    }
    '''

    private def descScript(String json = DESC, Map config = [:]) {
        return [
            echo: { String m -> },
            libraryResource: { String n -> json },
            configHelper: [get: { script, String key, String fallback = '' -> config.containsKey(key) ? config[key] : fallback }]
        ]
    }

    def setup() { helper.clearCache() }

    def "resolveJobs(ALPHA) includes line-agnostic + ALPHA-only, excludes BETA-only"() {
        when:
        def paths = helper.resolveJobs(descScript(), 'ALPHA').collect { it.path }

        then:
        paths.contains('Build_Full')
        paths.contains('Publish/ssomockserviceToArtifactory')   // ALPHA-only
        !paths.contains('docker/buildBaseImage')                 // BETA-only excluded
        paths.contains('Tests/get_latest_core_commit')
    }

    def "resolveJobs(BETA) includes BETA-only, excludes ALPHA-only"() {
        when:
        def paths = helper.resolveJobs(descScript(), 'BETA').collect { it.path }

        then:
        paths.contains('docker/buildBaseImage')                  // BETA-only
        !paths.contains('Publish/ssomockserviceToArtifactory')   // ALPHA-only excluded
        paths.contains('Build_Full')                              // line-agnostic
    }

    def "an alias entry with a distinct alias field emits BOTH canonical and the top-level alias"() {
        when:
        def jobs = helper.resolveJobs(descScript(), 'ALPHA')
        def common = jobs.findAll { it.scriptPath == 'cloud/common_install_ALPHA_BETA.groovy' }

        then:
        common.size() == 2
        common.find { it.path == 'Environment/common_install_ALPHA_BETA' && !it.isAlias }
        common.find { it.path == 'Create_MockStand' && it.isAlias }
    }

    def "an alias entry whose canonical IS the top-level name emits ONCE (no duplicate)"() {
        expect:
        helper.resolveJobs(descScript(), 'ALPHA').findAll { it.path == 'Build_Full' }.size() == 1
    }

    def "copyArtifactPermission, trigger and isNew are carried through"() {
        when:
        def jobs = helper.resolveJobs(descScript(), 'ALPHA')

        then:
        jobs.find { it.path == 'Tests/get_latest_core_commit' }.copyArtifactPermission == '*'
        jobs.find { it.path == 'nightly' }.trigger == 'cron:0 0 * * *'
        jobs.find { it.path == 'nightly' }.isNew == true
    }

    def "cronConfig trigger resolves from ci config with fallback"() {
        given:
        def json = '''
        {
          "schemaVersion": 1,
          "lines": { "ALPHA": { "coreRepo": "alpha.git" } },
          "jobModel": [
            { "canonical": "Environment/weekly_stand_refresh", "scriptPath": "cloud/weekly_stand_refresh.groovy", "roles": ["util"], "trigger": "cronConfig:weekly.refresh.cron|H 3 * * *" }
          ]
        }
        '''

        when:
        def configured = helper.resolveJobs(descScript(json, ['weekly.refresh.cron': 'H 4 * * *']), 'ALPHA')
        helper.clearCache()
        def fallback = helper.resolveJobs(descScript(json), 'ALPHA')

        then:
        configured[0].trigger == 'cron:H 4 * * *'
        fallback[0].trigger == 'cron:H 3 * * *'
    }

    def "getActiveTrains returns only the listed trains with their defs"() {
        when:
        def trains = helper.getActiveTrains(descScript())

        then:
        trains.keySet() == ['maint-1.13'] as Set
        trains['maint-1.13'].ciRef == 'develop/1.13.1'
        trains['maint-1.13'].warmPoolSize == 2
    }

    def "getLine returns per-line settings; getLineNames lists configured lines"() {
        expect:
        helper.getLine(descScript(), 'ALPHA').coreRepo == 'alpha.git'
        helper.getLine(descScript(), 'ALPHA').webhookSecretRefs.mr == 'alpha_webhook_secret_main'
        (helper.getLineNames(descScript()) as Set) == ['ALPHA', 'BETA'] as Set
    }

    def "missing/blank descriptor yields empty results (no crash)"() {
        given:
        def emptyScript = [ echo: { String m -> }, libraryResource: { String n -> '' } ]

        when:
        def jobs = helper.resolveJobs(emptyScript, 'ALPHA')
        helper.clearCache()
        def trains = helper.getActiveTrains(emptyScript)

        then:
        jobs == []
        trains == [:]
    }
}
