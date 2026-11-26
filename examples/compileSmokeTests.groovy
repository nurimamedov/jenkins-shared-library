@Library(['jsl_core_http', 'local-libs']) _
import jsl.utils.LogLevel
import jsl.utils.Logger
Logger.init(this, LogLevel.INFO)

def GITLAB_PROJECT_ID = '11876'
def GITLAB_CREDENTIAL_NAME = 'alpha_beta_tests_gitlab_token'
def commitSha
def mrId
def reason


def webhookSecret = 'emq69sw5vhcxe6k60iohl5yphhphywzfp2l9badr5itslqhe38f0vilzhgz9g7e0'
try {
    webhookSecret = configHelper.getWebhookSecret(this, 'alpha_smoke')
} catch (Exception e) {
    echo "WARN: using fallback webhook secret for alpha_smoke. ${e.message}"
}

pipeline {
    agent { label 'woi-rhel8-docker' }
    options {
        timeout(time: 3, unit: 'HOURS')
        ansiColor('xterm')
        timestamps ()
        skipDefaultCheckout()
        gitLabConnection gitLabConnection: 'gitlab.example.com', jobCredentialId: 'alpha_tech_user_gitlab_acces_Token', useAlternativeCredential: true
    }

    triggers {
        gitlab(
            triggerOnPush: false,
            triggerOnMergeRequest: true,
            triggerOnlyIfNewCommitsPushed: true,
            triggerOnAcceptedMergeRequest: false,
            triggerOnClosedMergeRequest: false,
            setBuildDescription: true,
            branchFilterType: 'All',
            pendingBuildName: 'CheckMR',
            secretToken: webhookSecret
        )
    }

    parameters {
        separator(
                name: "main_param",
                sectionHeader: "Основные параметры:",
                separatorStyle: "border-width: 0",
                sectionHeaderStyle: """
                background-color: #7ea6d3; text-align: center; padding: 4px; color: #343434;
                font-size: 22px; font-weight: normal; text-transform: uppercase;
                font-family: 'Orienta', sans-serif; letter-spacing: 1px; font-style: bold;
                """
        )
        string(
                name: "ALPHA_BETA_AUTOTEST_GIT_BRANCH",
                defaultValue: '$gitlabBranch',
                description: "Ветка ALPHA_BETA_AUTOTEST с которой будет собираться продукт",
                trim: true
        )
        choice(
                name: 'ARTIFACTORY_DEPLOY_REPO',
                choices: ['dev', 'qa'],
                description: 'Выбор конечного репозитория'
        )
        hidden(
                name: "PRODUCT_NAME",
                defaultValue: 'ALPHA',
                description: ''
        )
        hidden(
                name: "PRODUCT_GROUP",
                defaultValue: 'DIGITAL_BSS',
                description: 'https://refdata.example.com/browse/APP-2080'
        )
        hidden(
                name: "APPLICATION_ID",
                defaultValue: '51097',
                description: ''
        )
        separator(name: "additional_param", sectionHeader: "Дополнительные параметры",
                separatorStyle: "border-width: 0",
                sectionHeaderStyle: """
                background-color: #dbdb8e; text-align: center; padding: 4px; color: #343434;
                font-size: 22px; font-weight: normal; text-transform: uppercase;
                font-family: 'Orienta', sans-serif; letter-spacing: 1px; font-style: italic;
                """
        )
        string(
                name: "ALPHA_CI_GIT_BRANCH",
                defaultValue: "develop",
                description: "Ветка с которой запускается ci",
                trim: true
        )
    }

    stages {
        stage("Checkout and Merge") {
            steps {
                script {
                    mrId = env.gitlabMergeRequestIid
                    reason = "Tests compilation FAILED. [Restart MR checker job](${env.BUILD_URL}rebuild/parameterized)"

                    if (!mrId) {
                        error("FATAL: This job was not triggered by a Merge Request. Cannot proceed.")
                    }

                    echo "Fetching details for MR !${mrId}..."
                    def mrInfo = gitlabHelper.getMrInfo(this,GITLAB_PROJECT_ID, mrId, GITLAB_CREDENTIAL_NAME)
                    if (!mrInfo || mrInfo.state != 'opened') {
                        echo "Skipping build for MR !${mrId} as it is not 'opened' (current state: ${mrInfo.state})."
                        currentBuild.result = 'SUCCESS'
                        return
                    }
                    // Keep the MR head available if checkout, merge or push fails.
                    commitSha = mrInfo.sha
                    def sourceBranch = mrInfo.source_branch
                    def targetBranch = mrInfo.target_branch

                    echo "Source Branch: ${sourceBranch}"
                    echo "Target Branch: ${targetBranch}"

                    echo "Checking out target branch '${targetBranch}'..."
                    checkout([
                        $class: 'GitSCM',
                        branches: [[name: "${targetBranch}"]],
                        userRemoteConfigs: [[name: 'origin', url: 'https://gitlab.example.com/products/alpha/alpha_beta_autotest.git', credentialsId: configHelper.credential(this, 'git') ?: 'alpha_tech_user_username_with_password']]
                    ])

                    echo "Merging source branch 'origin/${sourceBranch}'..."
                    sh 'git config --global user.email "jenkins@example.com"'
                    sh 'git config --global user.name "Jenkins CI"'
                    sh "git merge origin/${sourceBranch}"

                    echo "Pushing the merge result back to the source branch to update the MR..."
                    withCredentials([gitUsernamePassword(credentialsId: configHelper.credential(this, 'git') ?: 'alpha_tech_user_username_with_password', gitToolName: 'Default')]) {
                        withEnv(["MR_SOURCE_BRANCH=${sourceBranch}"]) {
                            sh 'git push origin "HEAD:$MR_SOURCE_BRANCH"'
                        }
                    }

                    commitSha = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                    echo "New Commit SHA for status update: ${commitSha}"
                }
            }
        }
        stage('Build') {
            steps {
                script {
                    gitlabHelper.setPipelineStatus(this,GITLAB_PROJECT_ID, GITLAB_CREDENTIAL_NAME, commitSha, 'CheckMR', 'running')
                }
                withMaven(jdk: configHelper.getJdk(this, 'pom.xml', 'jdk-17'), maven: 'maven-3.6.3', globalMavenSettingsFilePath: mavenGlobalSettings(this)) {
                    sh 'mvn clean install -DskipTests'
                    sh 'mvn -pl system-test test-compile'
                }
            }
        }
    }
    post {
        failure {
            script {
                if (commitSha) {
                    gitlabHelper.setPipelineStatus(this,GITLAB_PROJECT_ID, GITLAB_CREDENTIAL_NAME, commitSha, 'CheckMR', 'failed')
                    gitlabHelper.postMRThread(this,reason, GITLAB_PROJECT_ID, mrId, GITLAB_CREDENTIAL_NAME)
                        try {
                            def mrInfo = gitlabHelper.getMrInfo(this, GITLAB_PROJECT_ID, env.gitlabMergeRequestIid, GITLAB_CREDENTIAL_NAME)
                            if (mrInfo) {
                                mattermostHelper.sendSimpleNotification(
                                    status: 'FAILURE',
                                    mrInfo: mrInfo,
                                    fallbackChannel: configHelper.getMattermostChannel(this),
                                    webhookCredentialId: configHelper.getMattermostCredential(this)
                                )
                            }
                        } catch (e) {
                            echo "Не удалось отправить уведомление о провале в Mattermost: ${e.toString()}"
                        }
                }
            }
        }
        success {
            script {
                if (commitSha) {
                    gitlabHelper.setPipelineStatus(this,GITLAB_PROJECT_ID, GITLAB_CREDENTIAL_NAME, commitSha, 'CheckMR', 'success')
                        try {
                            def mrInfo = gitlabHelper.getMrInfo(this, GITLAB_PROJECT_ID, env.gitlabMergeRequestIid, GITLAB_CREDENTIAL_NAME)
                            if (mrInfo) {
                                mattermostHelper.sendSimpleNotification(
                                    status: 'SUCCESS',
                                    mrInfo: mrInfo,
                                    fallbackChannel: configHelper.getMattermostChannel(this),
                                    webhookCredentialId: configHelper.getMattermostCredential(this)
                                )
                            }
                        } catch (e) {
                            echo "Не удалось отправить уведомление о провале в Mattermost: ${e.toString()}"
                        }
                }
            }
        }
        aborted {
            script {
                if (commitSha) {
                    gitlabHelper.setPipelineStatus(this,GITLAB_PROJECT_ID, GITLAB_CREDENTIAL_NAME, commitSha, 'CheckMR', 'canceled')
                }
            }
        }
        always {
            cleanWs()
        }
    }
}
