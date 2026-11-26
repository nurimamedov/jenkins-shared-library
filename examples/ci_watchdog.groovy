@Library(['jsl_core_http', 'local-libs']) _

// CI watchdog (Tasks 8.6 + 8.7). Runs on a schedule and:
//   8.7 — flags pipelines stuck in one stage > STUCK_MINUTES (via Jenkins wfapi).
//   8.6 — flags critical cron jobs whose heartbeat is older than HEARTBEAT_MAX_HOURS.
// Needs a Jenkins API credential (config key credential.jenkins_api) and the infra
// channel (mattermost.channel.infra). Registered via seed_job. Fails soft on errors.

pipeline {
    agent { label 'woi-rhel8-docker || woi-tmp-rhel8-docker' }
    options { timeout(time: 15, unit: 'MINUTES'); timestamps() }
    triggers { cron('H/15 * * * *') }
    parameters {
        string(name: 'STUCK_MINUTES', defaultValue: '30', description: 'Alert if a stage runs longer than this')
        string(name: 'HEARTBEAT_MAX_HOURS', defaultValue: '2', description: 'Alert if a cron heartbeat is older than this')
        string(name: 'CRON_JOBS', defaultValue: 'mock_stand_registry_maintenance,mock_stands_scheduler',
               description: 'Comma-separated heartbeat names to check')
    }
    stages {
        stage('Stuck pipeline check') {
            steps {
                script {
                    def infra = configHelper.get(this, 'mattermost.channel.infra', '') ?: configHelper.getMattermostChannel(this)
                    def webhook = configHelper.getMattermostCredential(this)
                    def jenkinsCred = configHelper.credential(this, 'jenkins_api')
                    if (!jenkinsCred) { echo 'No credential.jenkins_api configured; skipping stuck-pipeline check.'; return }
                    def now = System.currentTimeMillis()
                    def maxMin = (params.STUCK_MINUTES ?: '30') as double
                    try {
                        withCredentials([usernamePassword(credentialsId: jenkinsCred, usernameVariable: 'JU', passwordVariable: 'JT')]) {
                            // list currently-building runs
                            def running = sh(returnStdout: true, script: '''set +e
                                curl -sS -u "$JU:$JT" "''' + env.JENKINS_URL + '''api/json?tree=jobs[url,lastBuild[building,url]]&depth=2" || true
                            ''').trim()
                            def data = running ? readJSON(text: running) : [jobs: []]
                            (data.jobs ?: []).each { job ->
                                def lb = job.lastBuild
                                if (lb?.building && lb?.url) {
                                    def wf = sh(returnStdout: true, script: """set +e; curl -sS -u "\$JU:\$JT" "${lb.url}wfapi/describe" || true""").trim()
                                    if (wf) {
                                        def desc = readJSON(text: wf)
                                        def cur = (desc.stages ?: []).find { it.status == 'IN_PROGRESS' }
                                        if (cur && ciHealthHelper.isStuck((cur.startTimeMillis ?: 0L) as long, now, maxMin)) {
                                            mattermostHelper.sendSimpleNotification(
                                                status: 'WARNING',
                                                dedupeKey: "stuck-${lb.url}-${cur.name}",
                                                title: "🐌 Pipeline stuck in stage '${cur.name}'",
                                                text: "${lb.url} has been in '${cur.name}' for over ${maxMin as int} min.",
                                                fallbackChannel: infra, webhookCredentialId: webhook)
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e) { echo "Stuck-pipeline check failed: ${e.message}" }
                }
            }
        }
        stage('Cron heartbeat check') {
            steps {
                script {
                    def infra = configHelper.get(this, 'mattermost.channel.infra', '') ?: configHelper.getMattermostChannel(this)
                    def webhook = configHelper.getMattermostCredential(this)
                    def now = System.currentTimeMillis()
                    def maxHours = (params.HEARTBEAT_MAX_HOURS ?: '2') as double
                    (params.CRON_JOBS ?: '').split(',').collect { it.trim() }.findAll { it }.each { name ->
                        try {
                            def beat = ciHealthHelper.getHeartbeat(this, name)
                            if (ciHealthHelper.isStale(beat, now, maxHours)) {
                                mattermostHelper.sendSimpleNotification(
                                    status: 'WARNING',
                                    dedupeKey: "cron-stale-${name}",
                                    title: "💤 Cron '${name}' heartbeat is stale",
                                    text: "No successful run from '${name}' in over ${maxHours} h.",
                                    fallbackChannel: infra, webhookCredentialId: webhook)
                            }
                        } catch (e) { echo "Heartbeat check for ${name} failed: ${e.message}" }
                    }
                }
            }
        }
    }
}
