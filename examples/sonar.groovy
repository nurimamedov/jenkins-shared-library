@Library(['jsl_core_http', 'local-libs']) _
import jsl.utils.LogLevel
import jsl.utils.Logger
Logger.init(this, LogLevel.INFO)
def buildInfo = [:]
def sonarHost = 'sonar.example.com'
pipeline {
    agent { label 'woi-rhel8' }
    options {
        timeout(time: 1, unit: 'HOURS')
        ansiColor('xterm')
        timestamps ()
        gitLabConnection gitLabConnection: 'gitlab.example.com', jobCredentialId: 'gitlab_alpha_tech_user_secret_text_token', useAlternativeCredential: true
    }

    triggers {
        cron('0 1 * * 0')
    }
    
    parameters {
        // Основные параметры
        separator(
                name: "main_param",
                sectionHeader: "Основные параметры:",
                separatorStyle: "border-width: 0",
                sectionHeaderStyle: """
                background-color: #7ea6d3;
                text-align: center;
                padding: 4px;
                color: #343434;
                font-size: 22px;
                font-weight: normal;
                text-transform: uppercase;
                font-family: 'Orienta', sans-serif;
                letter-spacing: 1px;
                font-style: bold;
            """
        )

        string(
                name: "ALPHA_CORE_GIT_BRANCH",
                defaultValue: 'develop/1.13.1',
                description: "Ветка ALPHA_CORE с которой будет собираться продукт",
                trim: true
        )
    }

    stages {
        stage("Checkout") {
            steps {
                script {
                    echo("checkout ALPHA_CORE")
                    checkout changelog: true,
                            poll: true, scm: [
                            $class: 'GitSCM',
                            branches: [[name: "${ALPHA_CORE_GIT_BRANCH}"]],
                            userRemoteConfigs: [[name: 'origin1', url: configHelper.repo(this, 'alpha_core') ?: 'https://gitlab.example.com/products/alpha/alpha_core.git', credentialsId: configHelper.credential(this, 'git') ?: 'alpha_tech_user_username_with_password']]
                    ]

                    env.JDK_TOOL_NAME = configHelper.getJdkInfo(this, 'pom.xml').tool
                    def jdk = jdkHelper.install(this, env.JDK_TOOL_NAME)
                    env.JDK_HOME = jdk.home
                    env.JDK_TOOL_NAME = jdk.tool
                    currentBuild.displayName = "#${BUILD_NUMBER}(${ALPHA_CORE_GIT_BRANCH})"
                }
            }
        }
        stage('Sonar') {
            steps {
                    withEnv([
                            "SONAR_HOST=${sonarHost}",
                            "SONAR_CERTIFICATE=${env.WORKSPACE}/.sonar-server.crt",
                            "SONAR_TRUSTSTORE=${env.WORKSPACE}/.sonar-cacerts"
                    ]) {
                        sh '''
                            set -eu
                            sonarHost="${SONAR_HOST}"
                            sonarCertificate="${SONAR_CERTIFICATE}"
                            sonarTruststore="${SONAR_TRUSTSTORE}"

                            command -v openssl >/dev/null
                            test -f "${JDK_HOME}/lib/security/cacerts"
                            openssl s_client -showcerts -connect "${sonarHost}:443" -servername "${sonarHost}" </dev/null > "${sonarCertificate}.chain" 2>/dev/null
                            openssl x509 -in "${sonarCertificate}.chain" -out "${sonarCertificate}"
                            openssl x509 -in "${sonarCertificate}" -noout -checkhost "${sonarHost}"
                            cp "${JDK_HOME}/lib/security/cacerts" "${sonarTruststore}"
                            "${JDK_HOME}/bin/keytool" -importcert -noprompt -trustcacerts -alias sonar-example-build \
                                -file "${sonarCertificate}" -keystore "${sonarTruststore}" -storepass changeit
                        '''
                        withEnv(["MAVEN_OPTS=${env.MAVEN_OPTS ?: ''} -Djavax.net.ssl.trustStore=${env.SONAR_TRUSTSTORE} -Djavax.net.ssl.trustStorePassword=changeit"]) {
                            withMaven(jdk: env.JDK_TOOL_NAME, maven: 'maven-3.9.9', globalMavenSettingsFilePath: mavenGlobalSettings(this)) {
                        sh 'rm -rf ~/.m2/repository/com/example/alpha'
                        sh 'rm -rf ~/.m2/repository/com/example/common'
                        sh 'mvn --version'
                        sh "mvn clean verify sonar:sonar -P coverage -Dsonar.login=sqp_b03c4b1a9877391d81196a50d55619b19a04dbc3 -Dsonar.coverage.jacoco.xmlReportPaths=./coverage-test/target/coverage-report/jacoco.xml"
                            }
                        }
                    }
            }
        }

    }
    post {
        always {
            cleanWs()
        }
    }
}
