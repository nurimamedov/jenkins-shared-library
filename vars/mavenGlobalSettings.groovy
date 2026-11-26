// mavenGlobalSettings — provide the CI-repo global Maven settings to withMaven via a real file path,
// instead of a Config-File-Provider managed file (which needs Overall/Administer to create).
//
// Usage:  withMaven(jdk: ..., maven: ..., globalMavenSettingsFilePath: mavenGlobalSettings(this), options: [...]) { ... }
//
// Reads resources/maven-global-settings.xml (secret-free, @CI_MVN_USER@/@CI_MVN_PASS@ placeholders), injects
// the product tech-user Artifactory credential at build time, and writes a transient settings file in the build's
// @tmp dir (cleaned with the workspace). Returns its absolute path. Same security posture as a managed file with
// serverCredentialMappings — the credential only lives in a transient on-disk file during the build, never in git.

def call(script, String credentialsId = null) {
    def credId = credentialsId
    if (!credId) {
        try { credId = script.configHelper.credential(script, 'artifactory') } catch (ignored) { credId = null }
    }
    credId = credId ?: 'alpha_tech_user_username_with_password'
    def template = script.libraryResource('maven-global-settings.xml')
    def outPath = "${script.pwd(tmp: true)}/ci-global-settings.xml"
    script.withCredentials([script.usernamePassword(credentialsId: credId, usernameVariable: 'CI_MVN_USER', passwordVariable: 'CI_MVN_PASS')]) {
        def filled = template
            .replace('@CI_MVN_USER@', script.env.CI_MVN_USER ?: '')
            .replace('@CI_MVN_PASS@', script.env.CI_MVN_PASS ?: '')
        script.writeFile file: outPath, text: filled
    }
    return outPath
}
