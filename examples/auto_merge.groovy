@Library(['jsl_core_http', 'local-libs']) _

pipeline {
    agent { label 'woi-rhel8-docker || woi-tmp-rhel8-docker' }
    options { timeout(time: 10, unit: 'MINUTES'); timestamps() }
    triggers { cron('H/15 * * * *') }
    parameters {
        booleanParam(name: 'DRY_RUN', defaultValue: true,
                     description: 'If true, log decisions without performing merges')
        string(name: 'LABEL', defaultValue: '',
               description: 'GitLab label to filter MRs (empty -> mr.auto_merge.label from ci-config)')
        string(name: 'MIN_APPROVALS', defaultValue: '',
               description: 'Minimum approvals required (empty -> mr.auto_merge.min_approvals from ci-config)')
        string(name: 'PROJECT_ID', defaultValue: '',
               description: 'GitLab project ID (empty -> derived from ci-config git.project_id)')
    }
    stages {
        stage('Auto-merge scan') {
            steps {
                script {
                    if (configHelper.get(this, 'mr.auto_merge.enabled', 'false') != 'true') {
                        echo 'Auto-merge disabled (mr.auto_merge.enabled != true). Skipping.'
                        return
                    }

                    def projectId = (params.PROJECT_ID ?: '').trim() ?: configHelper.get(this, 'automerge.project_id', '')
                    if (!projectId) {
                        error 'No project ID (param PROJECT_ID or config automerge.project_id). Cannot scan MRs.'
                    }

                    def label = (params.LABEL ?: '').trim() ?: configHelper.get(this, 'mr.auto_merge.label', 'auto-merge')
                    int minApprovals = (params.MIN_APPROVALS ?: '').trim() ? (params.MIN_APPROVALS as int) : (configHelper.get(this, 'mr.auto_merge.min_approvals', '2') as int)
                    boolean dryRun = params.DRY_RUN

                    def credentialId = configHelper.get(this, 'automerge.token_credential', '') ?: configHelper.credential(this, 'git')

                    def results = autoMergeHelper.run(this, projectId, credentialId, [
                        label         : label,
                        minApprovals  : minApprovals,
                        dryRun         : dryRun
                    ])

                    echo "Auto-merge scan complete: ${results.size()} MR(s) evaluated."
                    results.each { r ->
                        echo "  MR !${r.iid}: ${r.merged ? 'MERGED' : (dryRun ? 'SKIP (dry-run)' : 'SKIP')} — ${r.reason}"
                    }
                }
            }
        }
    }
}