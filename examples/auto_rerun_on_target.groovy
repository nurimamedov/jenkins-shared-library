@Library(['jsl_core_http', 'local-libs']) _

// when something merges into a develop branch, every open MR targeting that
// branch may now be behind / conflicting. This job rebases each of them via the GitLab API
// (a successful rebase re-triggers CheckMR through the push webhook); if a rebase can't be
// done cleanly, it DMs the MR author so they can resolve it.
//
// Trigger it from a GitLab push webhook on develop branches (push_events), or run manually
// with TARGET_BRANCH set.

pipeline {
    agent { label 'linux' }

    options {
        ansiColor('xterm')
        timestamps()
        buildDiscarder(logRotator(numToKeepStr: '50'))
    }

    parameters {
        string(name: 'TARGET_BRANCH', defaultValue: '', description: 'Target branch that just received a merge (e.g. develop/1.12.2). Blank = env.gitlabTargetBranch')
        booleanParam(name: 'DRY_RUN', defaultValue: false, description: 'Log decisions without rebasing')
    }

    stages {
        stage('Resolve target') {
            steps {
                script {
                    env.RERUN_TARGET = (params.TARGET_BRANCH ?: env.gitlabTargetBranch ?: env.gitlabSourceBranch ?: '').trim()
                    if (!env.RERUN_TARGET) {
                        error('No target branch: pass TARGET_BRANCH or trigger from a push webhook')
                    }
                    echo "Rebasing open MRs targeting ${env.RERUN_TARGET}"
                }
            }
        }

        stage('Rebase open MRs') {
            steps {
                script {
                    def projectId = configHelper.get(this, 'autorerun.project_id', configHelper.get(this, 'gitlab.alpha_core.project_id', '1001')).trim()
                    def credentialId = configHelper.get(this, 'autorerun.token_credential', configHelper.get(this, 'gitlab.alpha_core.token_credential', 'gitlab_alpha_token')).trim()
                    def open = gitlabHelper.listOpenMergeRequests(this, projectId, credentialId, [targetBranch: env.RERUN_TARGET])
                    echo "Found ${open.size()} open MR(s) targeting ${env.RERUN_TARGET}"
                    open.each { mr ->
                        def iid = mr.iid?.toString()
                        if (mr.has_conflicts == true) {
                            echo "MR !${iid} already has conflicts — notifying author"
                            notifyAuthor(mr, env.RERUN_TARGET)
                            return
                        }
                        if (params.DRY_RUN) {
                            echo "MR !${iid}: WOULD REBASE"
                            return
                        }
                        def ok = gitlabHelper.rebaseMergeRequest(this, projectId, iid, credentialId)
                        if (!ok) {
                            echo "MR !${iid}: rebase not accepted — notifying author"
                            notifyAuthor(mr, env.RERUN_TARGET)
                        } else {
                            echo "MR !${iid}: rebase requested (CheckMR will re-run on push)"
                        }
                    }
                }
            }
        }
    }

    post {
        always { cleanWs() }
    }
}

def notifyAuthor(Map mr, String target) {
    try {
        def author = mr.author?.username ?: ''
        mattermostHelper.sendSimpleNotification(
            status: 'WARNING',
            dedupeKey: "auto-rerun-conflict-${mr.iid}-${target}",
            title: "⚠️ MR !${mr.iid} needs a manual rebase",
            text: "Target ${target} moved on and the rebase couldn't be done automatically. [${mr.title ?: 'MR'}](${mr.web_url ?: ''})",
            directRecipient: author,
            fallbackChannel: configHelper.getMattermostChannel(this),
            webhookCredentialId: configHelper.getMattermostCredential(this)
        )
    } catch (e) {
        echo "notify author of MR !${mr.iid}: ${e}"
    }
}
