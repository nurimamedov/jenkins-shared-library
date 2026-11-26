import spock.lang.Specification

// jdkHelper calls the configHelper global var; in unit tests that name resolves to the class,
// so its static calls are routed to a configHelper instance.
class JdkHelperSpec extends Specification {

    def helper = new jdkHelper()
    def config = new configHelper()
    def env = [PATH: '/usr/bin']
    def shScripts = []
    def script

    def setup() {
        config.clearCache()
        config.getClass().metaClass.static.getJdkArchiveUrl = { s, String tool -> config.getJdkArchiveUrl(s, tool) }
        config.getClass().metaClass.static.get = { s, String key, String dflt -> config.get(s, key, dflt) }
        script = [
            env: env,
            echo: { String msg -> println "ECHO: ${msg}" },
            libraryResource: { String name -> getClass().classLoader.getResourceAsStream('ci-config.properties').text },
            withEnv: { List vars, Closure body -> shScripts << vars; body() },
            sh: { Map args -> shScripts << args.script; 'openjdk version "25"\n/opt/jenkins/tools/jdks/java-25-openjdk\n' }
        ]
    }

    def cleanup() {
        GroovySystem.metaClassRegistry.removeMetaClass(config.getClass())
    }

    def "install returns the Jenkins tool when it is configured"() {
        given:
        script.tool = { Map args -> "/opt/jenkins/tools/jdks/${args.name}" }

        when:
        def jdk = helper.install(script, 'jdk-21')

        then:
        jdk == [home: '/opt/jenkins/tools/jdks/jdk-21', tool: 'jdk-21']
        shScripts.isEmpty()
        env.JAVA_HOME == null
    }

    def "install downloads jdk-25 from Artifactory when the Jenkins tool is missing"() {
        given:
        script.tool = { Map args -> throw new IOException("No jdk named ${args.name} found") }

        when:
        def jdk = helper.install(script, 'jdk-25')

        then:
        jdk == [home: '/opt/jenkins/tools/jdks/java-25-openjdk', tool: '']
        env.JAVA_HOME == '/opt/jenkins/tools/jdks/java-25-openjdk'
        env.PATH == '/opt/jenkins/tools/jdks/java-25-openjdk/bin:/usr/bin'
        shScripts[0]*.toString().contains('JDK_ARCHIVE_URL=https://artifactory.example.com/artifactory/generic-local/Jenkins/global-tools/java/java-25-openjdk-25.0.4.1.1-1.0.portable.jdk.x86_64.tar.xz')
        shScripts[0]*.toString().contains('JDK_INSTALL_DIR=/opt/jenkins/tools/jdks')
    }

    def "install rethrows when the tool is missing and no archive is configured"() {
        given:
        script.tool = { Map args -> throw new IOException("No jdk named ${args.name} found") }

        when:
        helper.install(script, 'jdk-17')

        then:
        thrown(IOException)
        shScripts.isEmpty()
    }
}
