import groovy.json.JsonOutput

// Capitalized helper name avoids collisions with mattermostHelper from external shared libraries.
// ============================================================
// USERNAME MAPPING: Jenkins/GitLab -> Mattermost
// Add entries here when source and Mattermost usernames differ
// ============================================================
@groovy.transform.Field
static final Map<String, String> JENKINS_TO_MATTERMOST = [
    'jdoe': 'john.doe',
    // Add more mappings as needed:
    // 'source_username': 'mattermost_username',
]

/**
 * Maps Jenkins username to Mattermost username.
 * Returns the mapped name if found, otherwise returns the original.
 */
private String _mapUsername(String jenkinsUser) {
    if (!jenkinsUser) return null
    def normalized = jenkinsUser.trim()
    return JENKINS_TO_MATTERMOST.get(normalized, JENKINS_TO_MATTERMOST.get(normalized.toLowerCase(), normalized))
}

private List<String> _buildDmCandidates(String rawUsername) {
    def normalizedRaw = rawUsername?.trim()
    if (!normalizedRaw) {
        return []
    }

    def candidates = new LinkedHashSet<String>()
    def mapped = _mapUsername(normalizedRaw)
    def lowerRaw = normalizedRaw.toLowerCase()
    def normalizedSeparators = lowerRaw.replace('_', '.').replace('-', '.')

    if (mapped && mapped != normalizedRaw) {
        candidates << mapped.trim()
    }

    candidates << normalizedRaw
    candidates << lowerRaw
    candidates << normalizedSeparators

    return candidates.findAll { it }.toList()
}

// Webhook payloads address a channel by its handle (the name in its URL), not by its display
// name. Mattermost derives the handle by lowercasing and dropping characters outside
// [a-z0-9_-]: display name "ci-alerts" lives at ~ci-alerts and "QA-alerts"
// at ~qa-alerts (checked in the platform team, 2026-10-09). Sending the display name, with '&' or
// with '-' in its place, is what made the webhook answer 404. "@user" DMs and the
// webhook-default sentinels pass through unchanged.
static String channelHandle(String channel) {
    def value = (channel ?: '').trim()
    if (!value || value.startsWith('@') || value in ['__webhook_default__', 'webhook-default', 'default']) {
        return value
    }
    return value.replaceFirst('^[#~]', '').toLowerCase().replaceAll('[^a-z0-9_-]', '')
}

// scheduled_mock_stands starts from parameterizedCron, whose cause is not a TimerTriggerCause.
static boolean hasTimerCause(List causes) {
    return (causes ?: []).any { cause ->
        def type = cause instanceof Map ? cause.get('_class') : null
        type == 'hudson.triggers.TimerTrigger$TimerTriggerCause' ||
            type == 'org.jenkinsci.plugins.parameterizedscheduler.ParameterizedTimerTriggerCause'
    }
}

// Mattermost echoes the hook id in its error body, and the id alone is enough to post as the bot.
static String redactWebhookId(String text) {
    return (text ?: '').replaceAll('incoming webhook [a-z0-9]{26}', 'incoming webhook <redacted>')
}

private boolean _isDisabledChannel(String channel) {
    def handle = channelHandle(channel)
    // Require an explicit destination so a webhook default cannot post to the disabled channel.
    return !handle || handle in ['ci-alerts', '__webhook_default__', 'webhook-default', 'default']
}

private String _sanitizeChannelName(String channel) {
    return channelHandle(channel)
}

// The human who triggered this run, or null for non-human (cron/upstream) runs.
// Used to decide personal DM delivery. Param INITIATING_USER/EXEC_USER wins so orchestrated
// runs can forward the real initiator.
private String _detectManualUser() {
    def fromParam = (env.INITIATING_USER ?: env.EXEC_USER ?: '').toString().trim()
    if (fromParam) {
        return fromParam
    }
    def causes = currentBuild?.getBuildCauses('hudson.model.Cause$UserIdCause')
    def u = (causes && !causes.isEmpty()) ? (causes[0]?.userId ?: causes[0]?.userName) : null
    return u ? u.toString().trim() : null
}

// True when this run was started by the Jenkins cron/timer (scheduled), not a human.
private boolean _isScheduledRun() {
    if ((env.SCHEDULED_RUN ?: '').toString().trim().toBoolean()) {
        return true
    }
    return hasTimerCause((currentBuild?.getBuildCauses() ?: []) as List)
}

// Prefer a direct cause; otherwise use the human causes retained by upstream builds.
private List<String> _xrayInitiatingUsers(List causes) {
    def direct = (causes ?: []).findAll { it._class == 'hudson.model.Cause$UserIdCause' }
    if (direct) {
        return direct.collect { (it.userId ?: '').toString().trim() }.unique()
    }
    def users = []
    for (cause in (causes ?: [])) {
        if (cause._class == 'hudson.model.Cause$UpstreamCause') {
            users.addAll(_xrayInitiatingUsers((cause.upstreamCauses ?: []) as List))
        }
    }
    return users.unique()
}

def notifyXrayInitiator(Map config = [:]) {
    try {
        def users = _xrayInitiatingUsers((currentBuild.getBuildCauses() ?: []) as List)
        if (users.size() != 1 || !users[0]) {
            echo 'MATTERMOST: Xray notification skipped: no unambiguous initiating user.'
            return false
        }
        // A known mapping or the same login only: never guess another person's username.
        def recipient = _mapUsername(users[0]).toLowerCase(Locale.ROOT)
        if (!(recipient ==~ /[a-z0-9][a-z0-9._-]{0,63}/)) {
            echo 'MATTERMOST: Xray notification skipped: unsupported initiating login.'
            return false
        }
        def credentialId = configHelper.getMattermostCredential(this)
        if (!credentialId || !env.BUILD_URL) {
            echo 'MATTERMOST ERROR: Xray notification requires a webhook credential and build URL.'
            return false
        }
        boolean reportsArchived = config.reportsArchived == true
        def status = config.status ?: currentBuild.currentResult ?: 'UNKNOWN'
        if (!reportsArchived && status != 'ABORTED') { status = 'FAILURE' }
        def reports = reportsArchived ? (config.reports ?: []).findAll { fileExists(it) } : []
        def details = !reportsArchived ? 'Не удалось сохранить отчёты.' :
            reports ? reports.collect { "[${it}](${env.BUILD_URL}artifact/${it})" }.join('\n') :
            'Отчёт не сформирован.'
        def text = "**${config.product} ${env.PRODUCT_VERSION ?: ''} · Xray #${env.BUILD_NUMBER}: ${status}**\n\n" +
            details + "\n\n[Лог](${env.BUILD_URL}console)"
        def sent = _send(credentialId, [channel: "@${recipient}", text: text], 30)
        if (!sent) { echo 'MATTERMOST ERROR: Xray personal notification not delivered.' }
        return sent
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "MATTERMOST: Xray personal notification failed (${e.class.simpleName})."
        return false
    }
}

def sendSimpleNotification(Map config) {
    def status = (config.get('status') ?: (currentBuild?.currentResult ?: 'INFO')).toString().toUpperCase()
    def mrInfo = config.get('mrInfo')
    def fallbackChannel = config.get('fallbackChannel')
    def webhookCredentialId = config.get('webhookCredentialId')
    def extraFields = config.get('extraFields', [])
    def explicitRecipient = config.get('recipientUsername')

    if (!webhookCredentialId || !fallbackChannel) {
        echo "MATTERMOST ERROR: Missing mandatory parameters 'webhookCredentialId' or 'fallbackChannel'."
        return
    }

    // Idempotency: if a dedupeKey is given and the last notification for that key had the
    // same status, skip it so reruns don't spam the channel with identical messages.
    def dedupeKey = config.get('dedupeKey')
    if (dedupeKey && _isDuplicateNotification(dedupeKey, status)) {
        echo "MATTERMOST: suppressing duplicate '${status}' notification for dedupeKey '${dedupeKey}' (unchanged since last send)."
        return
    }

    // global anti-spam rate limit. When enabled, cap channel posts to
    // notify.rate_limit.max_per_min (default 5) per rolling minute, so an alert storm
    // (e.g. many MRs failing at once) can't flood the channel. Best-effort (the shared
    // ci-metrics counter isn't locked); off by default so behavior is unchanged.
    try {
        if ((configHelper.get(this, 'notify.rate_limit.enabled', 'false')).toString().trim().toBoolean()) {
            int maxPerMin = ((configHelper.get(this, 'notify.rate_limit.max_per_min', '5')) ?: '5').toString().trim() as int
            def store = _loadJson('mattermost-rate-limit.json')
            def decision = applyRateLimit((store?.timestamps ?: []) as List, System.currentTimeMillis(), maxPerMin, 60000L)
            _saveJson('mattermost-rate-limit.json', [timestamps: decision.timestamps])
            if (!decision.allowed) {
                echo "MATTERMOST: rate limit (${maxPerMin}/min) reached; skipping '${status}' notification."
                return
            }
        }
    } catch (Exception e) {
        echo "MATTERMOST: rate-limit check failed (${e.class.simpleName}: ${e.message}); sending anyway."
    }

    def recipientCandidates = []
    def messageData


    if (mrInfo) {
        def targetUser = mrInfo.assignee ?: mrInfo.author
        def rawRecipient = explicitRecipient ?: targetUser?.username
        recipientCandidates = _buildDmCandidates(rawRecipient)
        messageData = _getPersonalizedMessage(status, recipientCandidates ? recipientCandidates[0] : null)
    } else {
        recipientCandidates = _buildDmCandidates(explicitRecipient)
        // Allow overriding defaults via config
        def customTitle = config.get('title')
        def customText = config.get('text')
        def customButton = config.get('button', "Открыть лог")

        if (status == 'SUCCESS') {
            messageData = [
                title: customTitle ?: "✅ Сборка успешна",
                text: customText ?: "Пайплайн завершился успешно.",
                button: customButton
            ]
        } else if (status == 'INFO') {
            messageData = [
                title: customTitle ?: "ℹ️ Информация о сборке",
                text: customText ?: "Статус обновлен.",
                button: customButton
            ]
        } else {
             messageData = [
                title: customTitle ?: "❌ Сборка провалена",
                text: customText ?: "Пайплайн упал.",
                button: customButton
            ]
        }
    }
    
    if (!messageData) {
        if (mrInfo) {
            echo "MATTERMOST WARNING: No template found for status: ${status}"
            return
        }
    }

    def color
    def actionUrl = env.BUILD_URL
    def fields = []

    if (mrInfo) {
        def gitlabMrUrl = mrInfo.web_url
        def projectPath = mrInfo.references.full.split('!')[0]
        def mrLink = "[!${mrInfo.iid}: ${mrInfo.title}](${gitlabMrUrl})"
        
        if (status == 'FAILURE') {
            color = "#D00000"
            actionUrl = "${env.BUILD_URL}console"
            fields = [
                [ short: true, title: "📦 Проект", value: projectPath ],
                [ short: true, title: "🕵️ Виновник", value: mrLink ],
                [ short: false, title: "🌱 Ветка", value: "`${mrInfo.source_branch}`" ]
            ]
        } else {
            color = "#36A64F"
            actionUrl = gitlabMrUrl
            fields = [
                [ short: true, title: "📦 Проект", value: projectPath ],
                [ short: true, title: "💎 Артефакт", value: mrLink ]
            ]
        }

    } else {
        // Status-based colors: SUCCESS=green, INFO=blue, WARNING=orange, ABORTED=gray, FAILURE=red
        if (status == 'SUCCESS') {
            color = "#36A64F"
        } else if (status == 'INFO') {
            color = "#3498DB"
        } else if (status == 'WARNING') {
            color = "#F39C12"
        } else if (status == 'ABORTED') {
            color = "#95A5A6"
        } else {
            color = "#D00000"
        }
        fields = [
             [ short: true, title: "🛠️ Задача", value: env.JOB_NAME ],
             [ short: true, title: "🔢 Сборка", value: "[#${env.BUILD_NUMBER}](${env.BUILD_URL})" ]
        ]
        
        // Only add default branch if not already provided in extraFields
        boolean branchProvided = extraFields?.any { it.title && it.title.toString().contains("Ветка") }
        if (!branchProvided) {
            def branchName = env.gitlabSourceBranch ?: env.BRANCH_NAME
            if (branchName) {
                 fields.add([ short: true, title: "🌿 Ветка", value: branchName ])
            } else {
                 fields.add([ short: true, title: "🌿 Ветка", value: 'неизвестна' ])
            }
        }
    }

    if (extraFields) {
        fields.addAll(extraFields)
    }
    
    def actionLink = "\n\n**[${messageData.button}](${actionUrl})**"

    def attachmentsPayload = [[
        fallback: messageData.title,
        color: color,
        title: messageData.title,
        text: messageData.text + actionLink,
        fields: fields
    ]]

    boolean dmSent = false
    for (candidate in recipientCandidates) {
        def dmPayload = [
            channel: "@${candidate}",
            attachments: attachmentsPayload
        ]
        echo "Attempting Mattermost DM delivery to @${candidate}"
        dmSent = _send(webhookCredentialId, dmPayload)
        if (dmSent) {
            break
        }
    }

    def anySent = dmSent
    if (!dmSent) {
        def targetChannel = _sanitizeChannelName(fallbackChannel)
        def useWebhookDefaultChannel = targetChannel in ['__webhook_default__', 'webhook-default', 'default']
        echo useWebhookDefaultChannel ? 'Sending fallback notification to webhook default channel' :
            "Sending fallback notification to channel: ${targetChannel}"
        def fallbackPayload = [
            attachments: attachmentsPayload
        ]
        def fallbackSent = useWebhookDefaultChannel ? _send(webhookCredentialId, fallbackPayload) :
            _postToChannel(webhookCredentialId, targetChannel, fallbackPayload)
        anySent = fallbackSent

        if (!fallbackSent && !_isDisabledChannel(targetChannel)) {
            echo "MATTERMOST ERROR: Failed to send notification to fallback channel ${targetChannel}."
        }
    }

    // Record what we sent so an identical rerun is suppressed next time.
    if (dedupeKey && anySent) {
        _recordNotificationSent(dedupeKey, status)
    }
}

private List<Map> _compactFields(List<Map> fields) {
    return (fields ?: []).findAll { field ->
        field && field.title && field.value != null && field.value.toString().trim()
    }
}

def sendDeliveryEvent(Map config = [:]) {
    def eventType = (config.get('eventType') ?: 'info').toString().trim().toLowerCase()
    def webhookCredentialId = config.get('webhookCredentialId')
    def fallbackChannel = config.get('fallbackChannel')

    if (!webhookCredentialId || !fallbackChannel) {
        echo "MATTERMOST ERROR: Missing webhookCredentialId or fallbackChannel for delivery event ${eventType}."
        return
    }

    def buildUrl = config.get('buildUrl') ?: env.BUILD_URL
    def vmName = config.get('vmName') ?: config.get('standVm') ?: config.get('machine')
    def standAlias = config.get('standAlias') ?: config.get('cname') ?: config.get('alias')
    def branch = config.get('branch') ?: config.get('alphaBranch') ?: config.get('ciBranch') ?: env.gitlabSourceBranch ?: env.BRANCH_NAME
    def failureCode = (config.get('failureCode') ?: '').toString().trim()
    def failureText = (config.get('failureText') ?: config.get('text') ?: '').toString().trim()
    def eventStatus = (config.get('status') ?: '').toString().trim().toUpperCase()

    def title = config.get('title')
    def text = config.get('text')
    def button = config.get('button')

    if (!eventStatus) {
        eventStatus = ['stand_failed', 'vm_failed', 'tests_failed'].contains(eventType) ? 'FAILURE' : 'SUCCESS'
    }

    switch (eventType) {
        case 'vm_ready':
            title = title ?: '🖥️ VM создана'
            text = text ?: "Виртуальная машина ${standAlias ?: vmName ?: 'N/A'} готова к дальнейшей установке."
            button = button ?: 'Открыть сборку'
            break
        case 'vm_failed':
            title = title ?: (failureCode == 'NO_CAPACITY' ? '⚠️ Не удалось создать VM: не хватает ресурсов' : '🚨 Ошибка создания VM')
            text = text ?: failureText ?: 'Создание виртуальной машины завершилось ошибкой.'
            button = button ?: 'Открыть логи'
            break
        case 'stand_ready':
            title = title ?: '✅ Стенд готов'
            text = text ?: "Стенд ${standAlias ?: vmName ?: 'N/A'} успешно подготовлен и доступен для проверки."
            button = button ?: 'Открыть сборку'
            break
        case 'stand_failed':
            title = title ?: (failureCode == 'NO_CAPACITY' ? '⚠️ Не удалось создать стенд: не хватает ресурсов' : '🚨 Ошибка создания стенда')
            text = text ?: failureText ?: 'Подготовка стенда завершилась ошибкой.'
            button = button ?: 'Открыть логи'
            break
        case 'tests_failed':
            title = title ?: '❌ Тесты провалились'
            text = text ?: failureText ?: 'Зафиксирован проблемный прогон тестов.'
            button = button ?: 'Открыть отчёт'
            break
        case 'ticket_created':
            title = title ?: '🎫 Создан тикет'
            text = text ?: 'Для проблемы создан тикет.'
            button = button ?: 'Открыть сборку'
            break
        default:
            title = title ?: 'ℹ️ Обновление доставки'
            text = text ?: 'Статус доставки обновлен.'
            button = button ?: 'Открыть сборку'
            break
    }

    def fields = _compactFields((config.get('extraFields') ?: []) + [
        [short: true, title: '🖥️ VM', value: vmName],
        [short: true, title: '🔗 Alias', value: standAlias],
        [short: true, title: '🌿 Ветка', value: branch],
        [short: true, title: '⚠️ Код', value: failureCode],
        [short: false, title: '📝 Причина', value: failureText.take(280)],
        [short: false, title: '🔗 Сборка', value: buildUrl ? "[Открыть](${buildUrl})" : '']
    ])

    sendSimpleNotification([
        status             : eventStatus,
        webhookCredentialId: webhookCredentialId,
        fallbackChannel    : fallbackChannel,
        recipientUsername  : config.get('recipientUsername'),
        title              : title,
        text               : text,
        button             : button,
        extraFields        : fields
    ])
}

// ============================================================
// COMPACT TEST REPORT — minimal 3-line notification
// ============================================================
def compactTestReportLines(Map config) {
    def lines = [
        "${config.icon} **${config.testLabel}: ${config.label}** | ⏱ ${config.duration ?: 'N/A'}",
        "ALPHA `${config.alphaVersion ?: '?'}` · BETA `${config.betaVersion ?: '?'}` · Tests `${config.testBranch ?: '?'}`",
        "[Отчёт](${config.reportUrl}) · [Сборка](${config.buildLink})"
    ]
    def dashboardRunUrl = config.dashboardRunUrl?.toString()?.trim()
    if (dashboardRunUrl) {
        lines << "Dashboard: ${dashboardRunUrl}"
    }
    return lines
}

def sendCompactTestReport(Map config = [:]) {
    def status = (config.get('status') ?: (currentBuild?.currentResult ?: 'SUCCESS'))
            .toString().toUpperCase()

    def webhookCredentialId = config.get('webhookCredentialId')
    def channel = config.get('channel', 'qa-alerts')
    def reportUrl = config.get('reportUrl')
    def buildLink = config.get('buildUrl') ?: env.BUILD_URL
    def duration = config.get('duration')

    def testBranch = config.get('testBranch')
    def alphaVersion = config.get('alphaVersion')
    def betaVersion = config.get('betaVersion')
    def testType = (config.get('testType', 'smoke') ?: 'smoke').toString().toLowerCase()
    
    def testLabel = config.get('testLabel') ?: (
        testType == 'integration' ? '🧪 Integration tests' :
        testType == 'smoke'       ? '💨 Smoke tests' :
                                   '🧪 Tests'
    )

    def title =
        (status == 'SUCCESS')  ? "✅ ${testLabel}: УСПЕХ" :
        (status == 'UNSTABLE') ? "⚠️ ${testLabel}: UNSTABLE" :
                                 "❌ ${testLabel}: ПРОВАЛ"


    if (!webhookCredentialId) {
        echo "MATTERMOST ERROR: Missing webhookCredentialId"
        return
    }

    def icon =
        (status == 'SUCCESS')  ? "✅" :
        (status == 'UNSTABLE') ? "⚠️" :
                                 "❌"
    def color =
        (status == 'SUCCESS')  ? "#36A64F" :
        (status == 'UNSTABLE') ? "#F39C12" :
                                 "#D00000"
    def label =
        (status == 'SUCCESS')  ? "УСПЕХ" :
        (status == 'UNSTABLE') ? "UNSTABLE" :
                                 "ПРОВАЛ"

    def lines = compactTestReportLines([
        icon: icon, testLabel: testLabel, label: label, duration: duration,
        alphaVersion: alphaVersion, betaVersion: betaVersion, testBranch: testBranch,
        reportUrl: reportUrl, buildLink: buildLink,
        dashboardRunUrl: config.get('dashboardRunUrl')
    ])

    def attachments = [[
        fallback: "${testLabel}: ${label}",
        color: color,
        text: lines.join('\n')
    ]]

    // Delivery policy (agreed):
    //   * DM the manual initiator ALWAYS (success + fail) — they ran it and are waiting.
    //   * Post to the channel ONLY for scheduled (cron) runs — keeps qa-alerts free of
    //     per-run manual noise. Cron runs have no human initiator, so they hit only the channel.
    // Caller may override via recipientUsername / scheduled; otherwise we auto-detect from the build cause.
    def manualUser = config.containsKey('recipientUsername') ?
        (config.get('recipientUsername')?.toString()?.trim()) : _detectManualUser()
    boolean scheduled = config.containsKey('scheduled') ?
        ((config.get('scheduled')) as boolean) : _isScheduledRun()

    if (manualUser) {
        for (candidate in _buildDmCandidates(manualUser)) {
            echo "Attempting test-report DM to @${candidate}"
            if (_send(webhookCredentialId, [channel: "@${candidate}", attachments: attachments])) {
                break
            }
        }
    }

    if (scheduled) {
        _postToChannel(webhookCredentialId, channel, [attachments: attachments])
    } else if (!manualUser) {
        echo 'MATTERMOST: test report not sent (no manual initiator and not a scheduled run).'
    }
}

// ============================================================
// FULL ALLURE REPORT (kept for backward compatibility)
// ============================================================
def sendAllureTestReport(Map config = [:]) {
    // Derive status if caller didn't pass it (backward compatible)
    def status = (config.get('status') ?: (currentBuild?.currentResult ?: 'SUCCESS'))
            .toString().toUpperCase()

    def reportUrl = config.get('reportUrl')
    def webhookCredentialId = config.get('webhookCredentialId')
    def channel = config.get('channel', 'qa-alerts')

    def passed = (config.get('passed', 0) ?: 0) as int
    def failed = (config.get('failed', 0) ?: 0) as int
    def broken = (config.get('broken', 0) ?: 0) as int
    def skipped = (config.get('skipped', 0) ?: 0) as int
    def total = (config.get('total', 0) ?: 0) as int

    // New: differentiate message type
    def testType = (config.get('testType', 'tests') ?: 'tests').toString().toLowerCase()
    def testLabel = config.get('testLabel') ?: (
        testType == 'integration' ? '🧪 Integration tests' :
        testType == 'smoke'       ? '💨 Smoke tests' :
                                   '🧪 Tests'
    )

    // Optional extra context (you already pass these in pipelines)
    def alphaBuild = config.get('alphaBuild')
    def betaBuild = config.get('betaBuild')
    def alphaBuildUrl = config.get('alphaBuildUrl')
    def betaBuildUrl = config.get('betaBuildUrl')
    def testBranch = config.get('testBranch')
    def gitlabBaseUrl = config.get('gitlabBaseUrl')
    def vmName = config.get('vmName') ?: env.VM_NAME
    def jobName = config.get('jobName') ?: env.JOB_NAME
    def buildLink = config.get('buildUrl') ?: env.BUILD_URL

    if (!webhookCredentialId) {
        echo "MATTERMOST ERROR: Missing webhookCredentialId for Allure report."
        return
    }

    // Color mapping: SUCCESS=green, UNSTABLE=orange, else red
    def color =
        (status == 'SUCCESS')  ? "#36A64F" :
        (status == 'UNSTABLE') ? "#F39C12" :
                                 "#D00000"

    def title =
        (status == 'SUCCESS')  ? "✅ ${testLabel}: УСПЕХ" :
        (status == 'UNSTABLE') ? "⚠️ ${testLabel}: UNSTABLE" :
                                 "❌ ${testLabel}: ПРОВАЛ"

    def text =
        "Тестирование завершено.\n" +
        "**Всего:** ${total} | **Прошло:** ${passed} | **Упало:** ${failed} | **Сломано:** ${broken} | **Пропущено:** ${skipped}\n" +
        (reportUrl ? "[Открыть отчёт](${reportUrl})" : "⚠️ Allure URL не задан") +
        "\n[Открыть сборку](${buildLink})"

    // Make branch link sane if they pass '/-/blob/' by mistake
    def branchUrl = null
    if (gitlabBaseUrl && testBranch) {
        branchUrl = gitlabBaseUrl.contains('/-/blob/')
            ? gitlabBaseUrl.replace('/-/blob/', '/-/tree/') + testBranch
            : gitlabBaseUrl + testBranch
    }

    def fields = [
        [ short: true, title: "✅ Прошло", value: "${passed}" ],
        [ short: true, title: "❌ Упало", value: "${failed}" ],
        [ short: true, title: "💔 Сломано", value: "${broken}" ],
        [ short: true, title: "⏩ Пропущено", value: "${skipped}" ],
        [ short: true, title: "🛠️ Job", value: jobName ?: "N/A" ],
        [ short: true, title: "🔢 Build", value: "[#${env.BUILD_NUMBER}](${buildLink})" ]
    ]

    if (vmName) {
        fields.add([ short: false, title: "🖥️ VM", value: "${vmName}" ])
    }

    if (alphaBuild) {
        fields.add([
            short: true,
            title: "ALPHA build",
            value: alphaBuildUrl ? "[${alphaBuild}](${alphaBuildUrl})" : "${alphaBuild}"
        ])
    }
    if (betaBuild) {
        fields.add([
            short: true,
            title: "BETA build",
            value: betaBuildUrl ? "[${betaBuild}](${betaBuildUrl})" : "${betaBuild}"
        ])
    }

    if (testBranch) {
        fields.add([
            short: false,
            title: "🌿 Tests branch",
            value: branchUrl ? "[${testBranch}](${branchUrl})" : "${testBranch}"
        ])
    }

    def payload = [
        attachments: [[
            fallback: title,
            color: color,
            title: title,
            text: text,
            fields: fields
        ]]
    ]

    _postToChannel(webhookCredentialId, channel, payload)
}


// Pseudo-random generator for message rotation
private int _pseudoRandomInt(long seed, int bound) {
    long multiplier = 0x5DEECE66DL
    long addend = 0xBL
    long mask = (1L << 48) - 1
    
    long nextSeed = (seed * multiplier + addend) & mask
    return (int)((nextSeed >>> 17) % bound)
}

private Map _getPersonalizedMessage(String status, String recipient) {
    def mention = recipient ? "Так, @${recipient}," : "Внимание!"
    
    def messageTemplates = [
        'FAILURE': [
            [ title: "🔥 ААААААААА", text: "${mention}, АХАХАХАХАХАХАХАХА ПОЧЕМУ ИМЕННО ТАК???", button: "ИДИ ИСПРАВЛЯЙ 🚒" ],
            [ title: "🔥 Апокалипсис сегодня.", text: "${mention} мы все умрем, но твой код умрет первым. Логи горят ярче, чем мои надежды на выходные.", button: "Тушить пожар (Console) 🚒" ],
            [ title: "☠️ Fatal Fatality.", text: "${mention} пайплайн сделал харакири. Он не выдержал твоего величия (или багов).", button: "Реанимировать труп 🚑" ],
            [ title: "🧊 Холодное лето 53-го.", text: "${mention} билд замерз и умер. Возможно, ему не хватило тепла твоей души (или памяти).", button: "Отогреть (Restart) ☕" ],
            [ title: "💣 Houston, we have a problem.", text: "${mention} отвалился маршевый двигатель. Мы падаем. Прощай, мир.", button: "Катапультироваться 🚀" ],
            [ title: "💩 Shit happens.", text: "${mention} ну ты понял. Вентилятор включился, и все полетело. Убирай за собой.", button: "Вызвать клининг 🧹" ],
            [ title: "🚧 Тупик.", text: "${mention} дальше дороги нет. Ты уперся в стену из NullPointerException.", button: "Разбить стену 🔨" ],
            [ title: "📉 Рынок обвалился.", text: "${mention} акции твоего кода упали до нуля. Инвесторы в панике.", button: "Объявить дефолт 💸" ],
            [ title: "🌵 Ежики плакали.", text: "${mention} кололись, но продолжали жрать этот код. Теперь они сдохли.", button: "Похоронить ежиков 🪦" ],
            [ title: "🧨 Минное поле.", text: "${mention} пайплайн сделал один шаг и красиво разлетелся на конфетти. Очень празднично, если не смотреть на логи.", button: "Собирать осколки 🧲" ],
            [ title: "🪦 Некролог билда.", text: "${mention} он был молод, наивен и верил в стабильные зависимости. Панихида в консоли, цветы не приносить.", button: "Прочитать завещание 📜" ],
            [ title: "📦 Посылка с сюрпризом.", text: "${mention} внутри оказался не релиз, а коробка стыда, обмотанная скотчем из stacktrace.", button: "Вскрыть коробку 🔪" ],
            [ title: "🧯 Пожарная тревога.", text: "${mention} датчики сработали, дым валит, sprinkler поливает прод. Красиво, но HR просил так больше не делать.", button: "Искать огнетушитель 🧯" ],
            [ title: "🥀 Романтика закончилась.", text: "${mention} Jenkins принес цветы, тесты принесли отказ. Свидание отменяется, ужин оплачиваешь ты.", button: "Читать отказ 💔" ],
            [ title: "🧾 Счет за хаос.", text: "${mention} инфраструктура выставила инвойс за моральный ущерб. Сумма неприятная, комментарий: 'сам виноват'.", button: "Оплатить логами 💳" ],
            [ title: "🏚️ Домик сложился.", text: "${mention} фундамент был из TODO, стены из костылей, крыша из надежды. Удивительно, что он вообще стоял.", button: "Разбирать завалы 🧱" ],
            [ title: "🕳️ Черная дыра.", text: "${mention} билд засосало туда, где исчезают артефакты, здравый смысл и последние полчаса жизни.", button: "Смотреть за горизонт событий 🛰️" ],
            [ title: "🧠 Мозг отказался.", text: "${mention} даже компилятор посмотрел на это и попросил отпуск за свой счет.", button: "Показать психотерапевту 🛋️" ],
            [ title: "🛑 Красный свет.", text: "${mention} пайплайн встал посреди перекрестка и делает вид, что так и было задумано.", button: "Толкать руками 🚗" ],
            [ title: "🧪 Эксперимент удался.", text: "${mention} доказано: если смешать спешку, надежду и неочевидный YAML, получается токсичный осадок.", button: "Надеть перчатки 🧤" ],
            [ title: "🗿 Памятник оптимизму.", text: "${mention} ты верил, что проскочит. Пайплайн тоже верил. Теперь у нас два наивных экспоната.", button: "Возложить логи 🕯️" ],
            [ title: "📉 Дно пробито.", text: "${mention} мы думали, ниже нельзя, но билд достал бур и ушел в геологию.", button: "Спускаться в шахту ⛏️" ],
            [ title: "🧱 Кирпич прилетел.", text: "${mention} это не ошибка, это архитектурная критика в физической форме.", button: "Искать каску 👷" ],
            [ title: "🪄 Магия не сработала.", text: "${mention} заклинание 'а у меня локально работает' отразилось и попало прямо в CI.", button: "Перезарядить палочку ✨" ],
            [ title: "ОГО.", text: "${mention}, снова ошибка?", button: "Ничего, пупсик, иди исправлять" ],
            [ title: "Я хотел сказать ЭТО.", text: "${mention}, иди чуточку отдохни", button: "Потому что скоро тебе исправлять баги тут" ],
            [ title: "🧻 Бумажная архитектура.", text: "${mention} все держалось на одном if-е и добром слове. If ушел, доброе слово не помогло.", button: "Размотать рулон 🧻" ],
            [ title: "🔋 Батарейка села.", text: "${mention} у пайплайна закончилась энергия терпеть этот цирк. Зарядка в логах, но она искрит.", button: "Подключить к розетке 🔌" ],
            [ title: "🚪 Дверь не туда.", text: "${mention} ты открыл MR, а там кладовка с багами и запахом старого техдолга.", button: "Закрыть и плакать 🚪" ],
            [ title: "🧷 Скрепка не выдержала.", text: "${mention} последний костыль героически держался до шага build. Помянем.", button: "Искать новую скрепку 📎" ],
            [ title: "🎲 Рандом сказал нет.", text: "${mention} генератор случайных чисел посмотрел на изменения и выбрал насилие над пайплайном.", button: "Кинуть кубик еще раз 🎲" ],
            [ title: "📺 мы показали этот фейл по телеку.", text: "Знаешь, ${mention},  никто не смеялся ", button: "Иди исправлять" ],
            [ title: "🧮 Не сошлось.", text: "${mention} математика простая: один MR плюс ноль проверок равно красная кнопка и коллективный вздох.", button: "Пересчитать руками 🧮" ],
            [ title: "🪤 Ловушка захлопнулась.", text: "${mention} приманка называлась 'маленький фикс'. На деле это была экскурсия в подвал.", button: "Освободить билд 🗝️" ],
            [ title: "🏦 Банк отказал.", text: "${mention} кредит доверия исчерпан. CI требует залог в виде нормальных тестов.", button: "Нести документы 🏦" ],
            [ title: "🧺 Грязное белье.", text: "${mention} пайплайн вывалил все наружу. Теперь у нас публичная стирка и очень громкий отжим.", button: "Запустить полоскание 🧼" ],
            [ title: "📚 Учебный пример.", text: "${mention} именно так в документации показывают раздел 'как не надо'. Спасибо за наглядность.", button: "Открыть методичку 📖" ],
            [ title: "🔨 Молоток нашел гвоздь.", text: "${mention} только гвоздем оказался билд, а молотком — твой последний коммит.", button: "Выпрямлять шляпку 🔩" ],
            [ title: "🧬 Мутация не прижилась.", text: "${mention} код эволюционировал в сторону красного статуса. Естественный отбор безжалостен.", button: "Вернуть в пробирку 🧫" ]
        ],
        'SUCCESS': [
            [ title: "🍰 The Cake is a Lie.", text: "${mention} на самом деле торта нет, но тесты прошли. Возьми с полки пирожок.", button: "Съесть (мёрж) 😋" ],
            [ title: "🚀 To the Moon!", text: "${mention} это было великолепно. Илон Маск звонил, спрашивал твои контакты.", button: "Улететь (мёрж) 🌕" ],
            [ title: "💎 Diamond Hands.", text: "${mention} ты удержал этот билд. Теперь он стоит миллионы. Фиксируй прибыль.", button: "Продать (мёрж) 💰" ],
            [ title: "🍺 Пятничный деплой.", text: "${mention} страшно, рискованно, но ты справился. За ваше здоровье!", button: "Чокнутьмся (мёрж) 🍻" ],
            [ title: "🦄 Единороги существуют.", text: "${mention} я видел один такой же идеальный MR... во сне. Ты волшебник.", button: "Оседлать (мёрж) ✨" ],
            [ title: "🕶️ Like a Boss.", text: "${mention} зашел, увидел, закоммитил, победил. Без лишних слов.", button: "Drop Mic (мёрж) 🎤" ],
            [ title: "🎖️ Медаль за отвагу.", text: "${mention} ты прошел через ад зависимостей и выжил. Герой нашего времени.", button: "Надеть медаль (мёрж) 🏅" ],
            [ title: "🧩 Пазл сложился.", text: "${mention} последняя деталь встала на место. Картина маслом.", button: "Повесить на стену (мёрж) 🖼️" ],
            [ title: "🃏 Ты обыграл Смерть.", text: "${mention} партия в шахматы была напряженной, но ты поставил мат. Жнец ушел точить косу к следующему разу.", button: "Забрать выигрыш (мёрж) 🏁" ],
            [ title: "🥃 Hold my beer.", text: "${mention} ты сказал «смотри как я могу» и, черт возьми, ты смог. Никто не верил, но ты перепрыгнул эту пропасть.", button: "Забрать пиво (мёрж) 🍺" ],
            [ title: "🎰 Казино всегда в выигрыше.", text: "${mention} но сегодня ты ограбил банк. Охрана (линтеры) проспала, камеры (тесты) были выключены. Беги!", button: "Угнать тачку и мёржить 🚓" ],
            [ title: "🍄 Галлюцинация.", text: "${mention} тесты зеленые, но я подозреваю, что сервер просто объелся грибов. Пока его не отпустило — проталкивай.", button: "Словить трип (мёрж) 😵‍💫" ],
            [ title: "🦾 Киберпанк, который мы заслужили.", text: "${mention} багов нет, есть только фичи. Твой имплант (код) прижился без отторжения. Wake the f*ck up, Samurai.", button: "Сжечь город (мёрж) 🏙️" ],
            [ title: "🕶️ Deal with it.", text: "${mention} очки опустились на лицо, взрыв на фоне, ты не оборачиваешься. Крутость этого MR зашкаливает.", button: "Включить слоу-мо (мёрж) 💥" ],
            [ title: "👺 Блат в канцелярии.", text: "${mention} тебя пропустили без очереди. Видимо, у тебя родственники в руководстве Ада, иначе я это объяснить не могу.", button: "Воспользоваться связями (мёрж) 🤝" ],
            [ title: "🧘 Нирвана достигнута.", text: "${mention} ты познал дзен. Код течет как река, тесты зелены как весенняя трава. Ом-м-м.", button: "Раствориться в вечности (мёрж) 🕉️" ],
            [ title: "🤐 Тихий час.", text: "${mention} тсс... Оно работает. Не дыши. Не кликай лишний раз. Просто медленно нажми Merge и уходи на цыпочках.", button: "Уйти по-английски 🤫" ],
            [ title: "🐈 У кошки 9 жизней.", text: "${mention} твой код потратил 8 из них, но выжил. Он мяукает и просит еды. Покорми его мёржем.", button: "Насыпать корм (мёрж) 🐟" ],
            [ title: "🧛 Граф Дракула одобряет.", text: "${mention} этот код не боится солнечного света и осиновых кольев. Он бессмертен. Изысканная работа.", button: "Укусить продакшен (мёрж) 🦇" ],
            [ title: "🧂 Соль, перец, по вкусу.", text: "${mention} ты шеф-повар. Идеальный баланс специй. Это блюдо (MR) достойно звезды Мишлен.", button: "Подать к столу (мёрж) 🍽️" ],
            [ title: "🎳 Страйк!", text: "${mention} одним шаром сбил все кегли (баги). Идеальная траектория. Чувак (The Dude) был бы доволен.", button: "Налить Белый Русский (мёрж) 🥛" ],
            [ title: "💸 Pay-to-Win.", text: "${mention} признавайся, ты задонатил админу, чтобы пройти этот уровень? Скилла тут явно не видно.", button: "Забрать лутбокс (мёрж) 🎁" ],
            [ title: "🦊 Хитрый лис.", text: "${mention} ты обвел всех вокруг пальца. Код выглядит подозрительно, но придраться не к чему. Гениальная афера.", button: "Спрятать добычу (мёрж) 💎" ],
            [ title: "💃 Танцуй, пока молодой.", text: "${mention} код пляшет чечетку на граблях, но ни разу не получил по лбу. Это искусство, а не программирование.", button: "Диско-шар крутится (мёрж) 🕺" ],
            [ title: "🌪️ Оседлал торнадо.", text: "${mention} вокруг хаос, коровы летают, а у тебя в центре бури тишина и покой. Ты повелитель стихий.", button: "Улететь в страну Оз (мёрж) 👠" ],
            [ title: "🧙‍♂️ Ты не пройдешь! А, нет, пройдешь.", text: "${mention} Гендальф отошел покурить, и Балрог (твой код) проскочил по мосту. Удачи братству кольца.", button: "Fly, you fools (мёрж) 🦅" ],
            [ title: "🌵 Кактус съеден.", text: "${mention} ты плакал, кололся, но продолжал жрать этот кактус. И вот он доеден. Вкусно? Нет. Полезно? Да.", button: "Вытащить иголки (мёрж) 🏜️" ],
            [ title: "🧼 Чисто сработано.", text: "${mention} ни отпечатков, ни свидетелей. Киллер (линтер) доволен. Заказ выполнен безупречно.", button: "Получить гонорар (мёрж) 💼" ],
            [ title: "📉 Техдолг to the moon.", text: "${mention} работает? Работает. А то, что это потом развалится, — проблема будущего тебя. Фиксируй прибыль.", button: "HODL и мёржить 🚀" ],
            [ title: "🎭 Синдром самозванца.", text: "${mention} ты сам не понимаешь, почему это сработало. Сидишь и ждешь, когда тебя разоблачат. Но пока — прокатило.", button: "Сделать умное лицо (мёрж) 🤓" ],
            [ title: "🧾 Аудит закрыл глаза.", text: "${mention} проверяющие моргнули ровно в нужный момент. Бумаги чистые, совесть в отпуске.", button: "Поставить печать (мёрж) ✅" ],
            [ title: "🎩 Фокус удался.", text: "${mention} из цилиндра достали зеленый билд. Как это работает — не спрашивай, иллюзионист нервничает.", button: "Поклониться залу (мёрж) 🎪" ],
            [ title: "🛗 Лифт поехал вверх.", text: "${mention} кнопки залипали, трос скрипел, но до этажа 'готово' добрались. Не прыгай внутри.", button: "Выйти красиво (мёрж) 🏢" ],
            [ title: "🏁 Финишная ленточка.", text: "${mention} ты пересек ее на дымящемся велосипеде без тормозов. Судьи делают вид, что так можно.", button: "Получить кубок (мёрж) 🏆" ],
            [ title: "🧠 Большой мозг.", text: "${mention} решение выглядит так, будто его придумали в 03:00, но тесты согласились. Значит, наука бессильна.", button: "Погладить извилины (мёрж) 🧠" ],
            [ title: "🧯 Пожар отменяется.", text: "${mention} все пришли с огнетушителями, а тут зеленый статус. Неловко, но приятно.", button: "Сдать огнетушитель (мёрж) 🧯" ],
            [ title: "📦 Посылка дошла.", text: "${mention} коробка мятая, наклейки кривые, но внутри рабочий билд. Почта CI удивила.", button: "Расписаться (мёрж) ✍️" ],
            [ title: "🪙 Монетка встала ребром.", text: "${mention} вероятность была сомнительная, физика возмущена, но результат зеленый. Не спорим с чудом.", button: "Забрать сдачу (мёрж) 🪙" ],
            [ title: "📈 График поверил в себя.", text: "${mention} метрики подняли голову, тесты перестали ныть, Jenkins даже почти улыбнулся.", button: "Зафиксировать рост (мёрж) 📊" ],
            [ title: "🔐 Сейф открыт.", text: "${mention} пароль был 'надежда', комбинация — 'перезапустить'. Содержимое: один годный MR.", button: "Забрать добычу (мёрж) 💼" ],
            [ title: "🧱 Кирпич лег ровно.", text: "${mention} редкий случай: не в окно, а в стену архитектуры. Даже штукатурка не плачет.", button: "Замуровать (мёрж) 🧱" ],
            [ title: "🧬 Мутация полезная.", text: "${mention} организм проекта не отторг изменения. Лаборанты аплодируют, пробирки звенят.", button: "Выпустить в среду (мёрж) 🧫" ],
            [ title: "ОЗАРЕНИЕ", text: "${mention}, ангелы улыбнулись, заиграла музыка небесных сфер", button: "И твой мерж пропустили 📖" ],
            [ title: "🕹️ Босс побежден.", text: "${mention} health bar тестов обнулился, лут выпал, музыка победы играет слишком громко.", button: "Забрать XP (мёрж) 🎮" ],
            [ title: "🥇 Золото без допинга.", text: "${mention} анализы чистые, билд зеленый, тренер плачет в раздевалке. Редкий спорт высоких достижений.", button: "На пьедестал (мёрж) 🥇" ],
            [ title: "🪄 Заклинание принято.", text: "${mention} CI сказал 'ладно, живи'. Магия сомнительная, но протокол не возражает.", button: "Спрятать гримуар (мёрж) 📕" ],
            [ title: "🧮 Баланс сошелся.", text: "${mention} дебет, кредит и здравый смысл внезапно встретились в одной строке. Бухгалтерия в шоке.", button: "Закрыть квартал (мёрж) 🧾" ],
            [ title: "📡 Сигнал пойман.", text: "${mention} среди шума, ретраев и страданий пробился зеленый импульс. Радиоастрономы хлопают.", button: "Передать на Землю (мёрж) 🛰️" ],
            [ title: "🧰 Гаечный ключ попал.", text: "${mention} ты крутил наугад, но гайка внезапно затянулась. Механики предпочли не задавать вопросов.", button: "Закрыть капот (мёрж) 🔧" ],
            [ title: "🏦 Кредит доверия продлен.", text: "${mention} банк CI пересмотрел рейтинг. Процент высокий, но MR одобрен.", button: "Подписать договор (мёрж) 🖊️" ],
            [ title: "🎬 Первый дубль.", text: "${mention} режиссер ожидал катастрофу, актеры забыли текст, но сцена почему-то вошла в финальный монтаж.", button: "Сказать 'снято' (мёрж) 🎥" ],
            [ title: "🧹 Пыль под ковер.", text: "${mention} все выглядит чисто. Да, ковер подозрительно высокий, но кто мы такие, чтобы спорить с зеленым билдом.", button: "Прижать ковер (мёрж) 🧹" ],
            [ title: "🔋 Заряд пошел.", text: "${mention} пайплайн ожил, лампочки загорелись, техдолг временно перестал делать вид, что он главный.", button: "Выдернуть зарядку (мёрж) 🔌" ],
            [ title: "🧷 Скрепка держит.", text: "${mention} решение выглядит канцелярски, зато не развалилось. Иногда офисные принадлежности сильнее архитектуры.", button: "Подшить в дело (мёрж) 📎" ],
            [ title: "🧪 Реакция стабильна.", text: "${mention} ничего не взорвалось, цвет раствора зеленый, лаборант перестал креститься.", button: "Разлить по релизам (мёрж) ⚗️" ],
            [ title: "🪜 Лестница достала.", text: "${mention} до продакшена еще высоко, но эта ступенька не сломалась. Уже статистическая аномалия.", button: "Лезть дальше (мёрж) 🪜" ],
            [ title: "📺 Финал сезона.", text: "${mention} сценаристы устали мучить билд и дали счастливую концовку. Критики ворчат, зрители мёржат.", button: "Включить титры (мёрж) 🍿" ],
            [ title: "🔨 Гвоздь забит.", text: "${mention} молоток был кривой, доска сомнительная, но конструкция держится. Не трогай.", button: "Повесить табличку (мёрж) 🔩" ],
            [ title: "🛟 Выплыл.", text: "${mention} воды было по шею, Jira махала с берега, но билд добрался до зеленой зоны.", button: "Сушить носки (мёрж) 🧦" ],
            [ title: "🎯 Попал в прод.", text: "${mention} мишень была маленькая, рука дрожала, но стрела прилетела ровно туда. Подозрительно профессионально.", button: "Забрать дротик (мёрж) 🎯" ]
        ]
    ]

    def options = messageTemplates[status]
    if (!options) { return null }
    
    long seed = System.currentTimeMillis() + env.BUILD_NUMBER.toInteger()
    int randomIndex = _pseudoRandomInt(seed, options.size())
    return options[randomIndex]
}

// Channel delivery with one fallback, so a channel the bot cannot post to (403: the bot is not
// a member; 404: no such handle in the webhook's team) does not silently drop the message.
private boolean _postToChannel(String credentialId, String channel, Map payload) {
    def handle = _sanitizeChannelName(channel)
    if (_send(credentialId, payload + [channel: handle])) {
        return true
    }
    if (_isDisabledChannel(handle)) { return false }
    def fallback = _sanitizeChannelName(configHelper.get(this, 'mattermost.channel.delivery_fallback', ''))
    if (!fallback || fallback == handle) {
        return false
    }
    echo "MATTERMOST WARNING: ~${handle} rejected the post; delivering it to ~${fallback} instead."
    return _send(credentialId, payload + [channel: fallback, text: "_Не удалось доставить в ~${handle}, пересылаю сюда._"])
}

private boolean _send(String credentialId, Map payload, int timeoutSeconds = 0) {
    if (_isDisabledChannel(payload.channel?.toString())) {
        echo 'MATTERMOST: notification suppressed: develop channel and implicit webhook destinations are disabled.'
        return false
    }
    // Force a consistent bot sender identity on every webhook post (server allows
    // username/icon override). Without this a post inherits the account that owns
    // whichever incoming webhook the credential maps to (e.g. the smoke webhook
    // surfaced as @alpha_beta_smoke_tests). A caller that sets its own username wins.
    if (!payload.containsKey('username')) {
        def botName = configHelper.get(this, 'mattermost.bot_username', '')
        if (botName) { payload.username = botName }
    }
    if (!payload.containsKey('icon_url')) {
        def botIcon = configHelper.get(this, 'mattermost.bot_icon_url', '')
        if (botIcon) { payload.icon_url = botIcon }
    }
    def payloadJson = JsonOutput.toJson(payload)
    def success = true
    InterruptedException interruption = null
    withCredentials([string(credentialsId: credentialId, variable: 'MM_WEBHOOK_URL')]) {
        def payloadFile = "mm_payload_${UUID.randomUUID().toString()}.json"
        def responseFile = "mm_response_${UUID.randomUUID().toString()}.txt"
        def httpCodeFile = "mm_http_${UUID.randomUUID().toString()}.txt"
        
        try {
            writeFile file: payloadFile, text: payloadJson
            echo "Attempting to send Mattermost notification to: ${payload.get('channel', 'UNKNOWN_CHANNEL')}"

            def curlExit = sh(
                script: """
                    set +e
                    http_code=\$(curl --silent --show-error ${timeoutSeconds > 0 ? "--connect-timeout 10 --max-time ${timeoutSeconds}" : ''} \\
                        -o ${responseFile} \\
                        -w '%{http_code}' \\
                        -X POST \\
                        -H 'Content-Type: application/json' \\
                        --data @${payloadFile} \\
                        "\$MM_WEBHOOK_URL")
                    curl_exit=\$?
                    printf '%s' "\$http_code" > ${httpCodeFile}
                    exit \$curl_exit
                """.stripIndent(),
                returnStatus: true
            )

            def httpCode = fileExists(httpCodeFile) ? readFile(httpCodeFile).trim() : ''
            def responseBody = fileExists(responseFile) ? readFile(responseFile).trim() : ''
            if (responseBody) {
                def safeBody = redactWebhookId(responseBody)
                echo "Mattermost response body: ${safeBody.take(500)}${safeBody.size() > 500 ? '...' : ''}"
            }

            def target = (payload.channel ?: '').toString()
            if (curlExit != 0) {
                echo "MATTERMOST ERROR: curl command failed with exit code ${curlExit}. Notification not sent."
                success = false
            } else if (!(httpCode ==~ /2\d\d/)) {
                echo "MATTERMOST API ERROR: Server returned HTTP ${httpCode ?: 'unknown'}."
                if (httpCode == '403' && !target.startsWith('@')) {
                    echo "MATTERMOST HINT: the webhook owner may not post to ~${target}; add the bot account to that channel."
                } else if (httpCode == '404' && !target.startsWith('@')) {
                    echo "MATTERMOST HINT: no channel ~${target} in the webhook's team; use the handle from the channel URL, not its display name."
                }
                success = false
            } else {
                echo "Mattermost notification successfully sent to ${payload.get('channel', 'unknown')} (HTTP ${httpCode})."
            }
        } catch (InterruptedException e) {
            interruption = e
            throw e
        } catch (Exception e) {
            echo "MATTERMOST CRITICAL EXCEPTION during curl execution: ${e.getMessage()}"
            success = false
        } finally {
            try {
                sh "rm -f ${payloadFile} ${responseFile} ${httpCodeFile} || true"
            } catch (Exception cleanupError) {
                throw interruption ?: cleanupError
            }
        }
    }

    return success
}

return this

// ---- notification idempotency (anti-duplicate suppression) ----

private boolean _isDuplicateNotification(String dedupeKey, String status) {
    return _shouldSuppress(_loadJson('mattermost-msg-cache.json'), dedupeKey, status)
}

private void _recordNotificationSent(String dedupeKey, String status) {
    _saveJson('mattermost-msg-cache.json', _withRecorded(_loadJson('mattermost-msg-cache.json'), dedupeKey, status))
}

// Pure decision logic (unit-tested): suppress only if the last send for this key had the same status.
static boolean _shouldSuppress(Map cache, String dedupeKey, String status) {
    if (!dedupeKey) { return false }
    def entry = (cache ?: [:])[dedupeKey]
    return entry instanceof Map && entry['status'] == status
}

static Map _withRecorded(Map cache, String dedupeKey, String status) {
    def m = (cache ?: [:])
    m[dedupeKey] = [status: status, timestamp: System.currentTimeMillis()]
    return m
}

// ---- consecutive MR build-failure escalation ----

int incrementMrFailureCount(String mrId) {
    def counts = _loadJson('mr-failures.json')
    def n = bumpFailure(counts, mrId)
    _saveJson('mr-failures.json', counts)
    return n
}

void resetMrFailureCount(String mrId) {
    _saveJson('mr-failures.json', clearFailure(_loadJson('mr-failures.json'), mrId))
}

/** Pure (unit-tested): increment the consecutive-failure counter for an MR. */
static int bumpFailure(Map counts, String mrId) {
    if (!mrId) { return 0 }
    def n = (((counts ?: [:])[mrId] ?: 0) as int) + 1
    counts[mrId] = n
    return n
}

/** Pure (unit-tested): clear an MR's failure counter (call on success). */
static Map clearFailure(Map counts, String mrId) {
    def m = (counts ?: [:])
    if (mrId) { m.remove(mrId) }
    return m
}

/**
 * Pure (unit-tested): decide whether a new notification may be sent given the prior send
 * timestamps (epoch millis). Prunes entries older than the window, allows the send iff fewer
 * than maxPerWindow remain, and (when allowed) appends now. Returns [allowed, timestamps].
 * Rate limit (default 5 per 60s window).
 */
static Map applyRateLimit(List priorMillis, long nowMillis, int maxPerWindow, long windowMs) {
    def recent = (priorMillis ?: []).collect { it as long }.findAll { (nowMillis - it) < windowMs && (nowMillis - it) >= 0 }
    boolean allowed = recent.size() < maxPerWindow
    if (allowed) { recent << nowMillis }
    return [allowed: allowed, timestamps: recent]
}

// ---- generic Artifactory JSON store (generic-dev-local/ci-metrics/<file>) ----

private Map _loadJson(String fileName) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${fileName}"
    def data = [:]
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def bodyFile = "mm_json_${UUID.randomUUID()}.json"
            def code = sh(returnStdout: true, script: """
                set +e
                curl -sS -o ${bodyFile} -w '%{http_code}' -u "\$AF_U:\$AF_P" "${url}"
            """).trim()
            if (code == '200' && fileExists(bodyFile)) {
                def txt = readFile(bodyFile).trim()
                if (txt) { data = new groovy.json.JsonSlurperClassic().parseText(txt) }
            }
            sh "rm -f ${bodyFile}"
        }
    } catch (Exception e) {
        echo "MATTERMOST: could not load ${fileName} (${e.class.simpleName}: ${e.message}); treating as empty."
    }
    return data ?: [:]
}

private void _saveJson(String fileName, Map data) {
    def base = (configHelper.getArtifactoryUrl(this) ?: 'https://artifactory.example.com/artifactory').replaceAll('/+$', '')
    def cred = configHelper.credential(this, 'artifactory') ?: 'alpha_tech_user_username_with_password'
    def url  = "${base}/generic-dev-local/ci-metrics/${fileName}"
    try {
        withCredentials([usernamePassword(credentialsId: cred, usernameVariable: 'AF_U', passwordVariable: 'AF_P')]) {
            def f = "mm_json_${UUID.randomUUID()}.json"
            writeFile file: f, text: groovy.json.JsonOutput.toJson(data)
            sh """set +e; curl -sS -u "\$AF_U:\$AF_P" -X PUT --data-binary @${f} "${url}" >/dev/null; rm -f ${f}"""
        }
    } catch (Exception e) {
        echo "MATTERMOST: could not save ${fileName} (${e.class.simpleName}: ${e.message})."
    }
}
// ---- live build progress ----
// NOTE: incoming webhooks can't edit a previously posted message,
// so each transition posts a fresh, compact status line rather than editing one in place. State
// is kept in Artifactory (ci-metrics/build-progress.json) keyed by dedupeKey.

// Pure: render a checklist line from a list of [name, status] stage maps.
String _renderProgress(List stages) {
    def icon = { s ->
        switch ((s ?: '').toString().toLowerCase()) {
            case 'success': case 'done': return '✅'
            case 'running': case 'in_progress': return '⏳'
            case 'failed': case 'failure': return '❌'
            default: return '⬜'
        }
    }
    return (stages ?: []).collect { "${icon(it.status)} ${it.name}" }.join('  →  ')
}

void startProgressThread(script, String dedupeKey, String title, List stageNames) {
    def stages = (stageNames ?: []).collect { [name: it, status: 'pending'] }
    def store = _loadJson('build-progress.json')
    store[dedupeKey] = [title: title, stages: stages]
    _saveJson('build-progress.json', store)
    _postProgress(script, dedupeKey, title, stages, "${title}\n${_renderProgress(stages)}", 'INFO')
}

void updateProgress(script, String dedupeKey, String stageName, String status) {
    def store = _loadJson('build-progress.json')
    def entry = store[dedupeKey] ?: [title: dedupeKey, stages: []]
    def stages = entry.stages ?: []
    def hit = stages.find { it.name == stageName }
    if (hit) { hit.status = status } else { stages << [name: stageName, status: status] }
    entry.stages = stages
    store[dedupeKey] = entry
    _saveJson('build-progress.json', store)
    def mmStatus = (status ?: '').toLowerCase() in ['failed', 'failure'] ? 'FAILURE' : 'INFO'
    _postProgress(script, dedupeKey, entry.title, stages, "${entry.title}\n${_renderProgress(stages)}", mmStatus)
}

void finishProgress(script, String dedupeKey, String status, String linksText = '') {
    def store = _loadJson('build-progress.json')
    def entry = store[dedupeKey] ?: [title: dedupeKey, stages: []]
    def ok = (status ?: '').toUpperCase() in ['SUCCESS', 'OK']
    def header = ok ? "✅ ${entry.title} finished" : "❌ ${entry.title} failed"
    def text = "${header}\n${_renderProgress(entry.stages ?: [])}${linksText ? '\n' + linksText : ''}"
    store.remove(dedupeKey)
    _saveJson('build-progress.json', store)
    _postProgress(script, dedupeKey, entry.title, entry.stages ?: [], text, ok ? 'SUCCESS' : 'FAILURE')
}

private void _postProgress(script, String dedupeKey, String title, List stages, String text, String status) {
    try {
        // Unique dedupeKey per transition so the anti-duplicate suppression doesn't drop it.
        def doneCount = (stages ?: []).count { (it.status ?: '').toString().toLowerCase() in ['success', 'done', 'failed', 'failure'] }
        sendSimpleNotification(
            status: status,
            dedupeKey: "progress-${dedupeKey}-${doneCount}-${status}",
            title: title,
            text: text,
            fallbackChannel: configHelper.getMattermostChannel(script),
            webhookCredentialId: configHelper.getMattermostCredential(script)
        )
    } catch (e) {
        script.echo "progress post (${dedupeKey}): ${e}"
    }
}
