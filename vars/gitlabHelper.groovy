@Library(['jsl_core_http'])_

import groovy.json.JsonSlurperClassic
import groovy.json.JsonOutput
import jsl.utils.Logger
import java.net.URLEncoder

@groovy.transform.Field
def GITLAB_API_URL = 'https://gitlab.example.com/api/v4'
@groovy.transform.Field
final String NX_TECH_USER = 'nx_tech_user'
@groovy.transform.Field
Logger logger

def enc(value) {
    URLEncoder.encode(String.valueOf(value), 'UTF-8')
}

def gitlabRequest(script, String endpoint, String credentialId, String modeHttp='GET', String requestBody = '') {
    def result = [status: null, body: null, headers: null]
    script.withCredentials([string(credentialsId: credentialId, variable: 'GITLAB_API_TOKEN')]) {
        try {
            def requestArgs = [
                httpMode: modeHttp,
                url: "${GITLAB_API_URL}${endpoint}",
                customHeaders: [[name: 'PRIVATE-TOKEN', value: GITLAB_API_TOKEN, maskValue: true]],
                contentType: 'APPLICATION_JSON',
                acceptType: 'APPLICATION_JSON',
                responseHandle: 'STRING',
                validResponseCodes: '100:599'
            ]

            if (requestBody) {
                requestArgs.requestBody = requestBody
            }

            def response = script.httpRequest(requestArgs)
            result.status = response.status
            result.headers = response.headers
            result.body = response.content

            if (modeHttp == 'GET' && response.content?.trim()) {
                def jsonSlurper = new JsonSlurperClassic()
                result.body = jsonSlurper.parseText(response.content)
            }

            if (logger == null) { logger = new Logger(script) }
            logger.debug("Response status: ${response.status}")
            logger.debug("Response: ${response.content}")
            logger.debug("Headers: ${response.headers}")
        }
        catch(Exception e) {
            if (logger == null) { logger = new Logger(script) }
            logger.error('Cant get response from gitlab')
            logger.error(e.toString())
        }
    }
    return result
}

def resolveGitlabRef(script, String projectId, String credentialId) {
    if (script.env.gitlabSourceBranch?.trim()) {
        return script.env.gitlabSourceBranch.trim()
    }
    if (script.env.gitlabBranch?.trim()) {
        return script.env.gitlabBranch.trim()
    }
    if (script.env.gitlabMergeRequestIid?.trim()) {
        def mrResponse = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(script.env.gitlabMergeRequestIid)}", credentialId, 'GET', '')
        if (mrResponse.status == 200 && mrResponse.body?.source_branch) {
            return mrResponse.body.source_branch
        }
    }
    if (script.env.gitlabTargetBranch?.trim()) {
        return script.env.gitlabTargetBranch.trim()
    }
    return null
}

def commitExistsInProject(script, String projectId, String credentialId, String commitSha) {
    if (!commitSha) {
        return false
    }
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/repository/commits/${enc(commitSha)}", credentialId, 'GET', '')
    return response.status == 200
}

def getLastBranchCommit(script, String projectId, String credentialId, String branchOrTag) {
    if (logger == null) { logger = new Logger(script) }
    String commitSha
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/repository/commits?per_page=1&ref_name=${enc(branchOrTag)}", credentialId, 'GET', '')
    if (response.status == 200 && response.body) {
        commitSha = response.body[0]['id']
        logger.info("For ${branchOrTag} last COMMIT SHA = ${commitSha}")
    }
    else {
        logger.error("COMMIT SHA has not recieved!!! HTTP Status: ${response.status}, response: ${response.body}")
    }
    return commitSha
}

def setPipelineStatus(script, String projectId, String credentialId, String commitSha, String label, String state, String buildUrl = '') {
    if (logger == null) { logger = new Logger(script) }
    def targetUrl = buildUrl ?: script.currentBuild.absoluteUrl
    def resolvedRef = resolveGitlabRef(script, projectId, credentialId)
    logger.info("Setting pipeline status for commit ${commitSha}: ${state}")
    logger.info("Build URL: ${targetUrl}")
    logger.info("Resolved ref: ${resolvedRef}")

    if (!commitSha) {
        logger.error('Commit SHA is empty. Status of pipeline has not been updated!')
        return
    }

    if (!commitExistsInProject(script, projectId, credentialId, commitSha)) {
        logger.error("Commit ${commitSha} is not visible in project ${projectId}. Status of pipeline has not been updated!")
        return
    }

    def endpoint = "/projects/${enc(projectId)}/statuses/${enc(commitSha)}" +
            "?state=${enc(state)}" +
            "&name=${enc(label)}" +
            "&target_url=${enc(targetUrl)}" +
            "&description=${enc(state)}"

    if (resolvedRef) {
        endpoint += "&ref=${enc(resolvedRef)}"
    }

    def response = gitlabRequest(script, endpoint, credentialId, 'POST', '')
    logger.info("GitLab API response status: ${response.status}")
    logger.info("GitLab API response body: ${response.body}")

    if (response.status == 201 || response.status == 200 ) {
        logger.info("Status of pipeline was updated on '${state}'!")
    }
    else {
        logger.error("Status of pipeline has not been updated! HTTP Status: ${response.status}, response: ${response.body}")
    }
}

def getCommitTags(script, String projectId, String credentialId, String commitSha) {
    if (logger == null) { logger = new Logger(script) }
    def tags = []
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/repository/commits/${enc(commitSha)}/refs", credentialId, 'GET', '')
    if (response.status == 200 && response.body) {
        response.body.each { refs ->
            if (refs.type == 'tag') {
                tags.add(refs.name)
            }
        }
        logger.info("For commit ${commitSha} tags list: ${tags}")
    }
    else {
        logger.error("Searching TAG Error!!! HTTP Status: ${response.status}, response: ${response.body}")
    }
    return tags
}

def getRepoVariables(script, String projectId, String credentialId) {
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/variables/", credentialId, 'GET', '')
    return response.status == 200 ? response.body : null
}

String normalizeVariableSuffix(String value) {
    return (value ?: '').trim().replaceAll('[^A-Za-z0-9]', '_')
}

String coreProcessedCommitVariableKey(String product, String version) {
    String productPrefix = (product ?: '').trim().toUpperCase()
    String normalizedVersion = normalizeVariableSuffix(version)

    if (!(productPrefix in ['ALPHA', 'BETA'])) {
        throw new IllegalArgumentException("Unsupported core product for processed commit state: ${product}")
    }
    if (!normalizedVersion) {
        throw new IllegalArgumentException("Version is required for ${productPrefix} core processed commit state")
    }

    return "${productPrefix}_CORE_PROCESSED_COMMIT_${normalizedVersion}"
}

private Map defaultCoreProcessedCommitConfig(String product) {
    switch ((product ?: '').trim().toLowerCase()) {
        case 'alpha':
            return [projectId: '1001', credentialId: 'gitlab_alpha_token']
        case 'beta':
            return [projectId: '1002', credentialId: 'gitlab_beta_tech_user_access_token_rev']
        default:
            return [projectId: '', credentialId: '']
    }
}

private Map resolveCoreProcessedCommitConfig(script, String product, Map config = [:]) {
    String productPrefix = (product ?: '').trim().toUpperCase()
    Map defaults = defaultCoreProcessedCommitConfig(product)
    String projectId = (
        config.projectId ?:
        script.env["${productPrefix}_CORE_PROJECT_ID"] ?:
        defaults.projectId ?:
        ''
    ).toString().trim()
    String credentialId = (
        config.credentialId ?:
        script.env["${productPrefix}_CORE_GITLAB_TOKEN_CRED"] ?:
        defaults.credentialId ?:
        ''
    ).toString().trim()

    if (!projectId) {
        script.error("GitLab project id is required for ${productPrefix} core processed commit state")
    }
    if (!credentialId) {
        script.error("GitLab token credential id is required for ${productPrefix} core processed commit state")
    }

    return [projectId: projectId, credentialId: credentialId]
}

Map getProjectVariable(script, String projectId, String credentialId, String key) {
    return gitlabRequest(script, "/projects/${enc(projectId)}/variables/${enc(key)}", credentialId, 'GET', '')
}

void createProjectVariable(script, String projectId, String credentialId, String key, String value) {
    def requestBody = JsonOutput.toJson([
        key: key,
        value: value,
        variable_type: 'env_var',
        protected: false,
        masked: false
    ])
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/variables", credentialId, 'POST', requestBody)
    if (!(response.status in [200, 201])) {
        script.error("Failed to create GitLab variable ${key}. HTTP Status: ${response.status}, response: ${response.body}")
    }
}

void updateProjectVariable(script, String projectId, String credentialId, String key, String value) {
    def requestBody = JsonOutput.toJson([
        value: value,
        variable_type: 'env_var',
        protected: false,
        masked: false
    ])
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/variables/${enc(key)}", credentialId, 'PUT', requestBody)
    if (!(response.status in [200, 201])) {
        script.error("Failed to update GitLab variable ${key}. HTTP Status: ${response.status}, response: ${response.body}")
    }
}

void upsertProjectVariable(script, String projectId, String credentialId, String key, String value) {
    def response = getProjectVariable(script, projectId, credentialId, key)

    if (response.status == 200) {
        updateProjectVariable(script, projectId, credentialId, key, value)
        return
    }
    if (response.status == 404) {
        createProjectVariable(script, projectId, credentialId, key, value)
        return
    }

    script.error("Failed to read GitLab variable ${key}. HTTP Status: ${response.status}, response: ${response.body}")
}

String getCoreProcessedCommit(script, String product, String version, Map config = [:]) {
    if (logger == null) { logger = new Logger(script) }

    Map resolvedConfig = resolveCoreProcessedCommitConfig(script, product, config)
    String key = coreProcessedCommitVariableKey(product, version)
    def response = getProjectVariable(script, resolvedConfig.projectId, resolvedConfig.credentialId, key)

    if (response.status == 404) {
        logger.info("GitLab variable ${key} is missing; treating ${product} ${version} as first run")
        return ''
    }
    if (response.status != 200) {
        script.error("Failed to read GitLab variable ${key}. HTTP Status: ${response.status}, response: ${response.body}")
    }

    return (response.body?.value ?: '').toString().trim()
}

void setCoreProcessedCommit(script, String product, String version, String commitSha, Map config = [:]) {
    if (logger == null) { logger = new Logger(script) }

    String normalizedCommit = (commitSha ?: '').trim()
    if (!(normalizedCommit ==~ /^[0-9a-fA-F]{7,40}$/)) {
        script.error("Invalid commit sha for ${product} ${version}: ${commitSha}")
    }

    Map resolvedConfig = resolveCoreProcessedCommitConfig(script, product, config)
    String key = coreProcessedCommitVariableKey(product, version)
    logger.info("Setting GitLab variable ${key} to commit ${normalizedCommit.take(12)}")
    upsertProjectVariable(script, resolvedConfig.projectId, resolvedConfig.credentialId, key, normalizedCommit)
}

def getMergeApprovals(script, String projectId, String mrId, String credentialId) {
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/approvals", credentialId, 'GET', '')
    def approvals = response.status == 200 ? response.body : null
    if (approvals) {
        approvals = approvals.approved_by.collect { it.user.username.toLowerCase() }
    }
    return approvals
}

def getParticipants(script, String projectId, String mrId, String credentialId) {
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/participants", credentialId, 'GET', '')
    def participants = response.status == 200 ? response.body : null
    if (participants) {
        participants = participants.collect { it.username.toLowerCase() }
    }
    return participants
}

def compareTags(script, String projectId, String firstTag, String secondTag, String credentialId) {
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/repository/compare?from=${enc(firstTag)}&to=${enc(secondTag)}", credentialId, 'GET', '')
    return response.status == 200 ? response.body : null
}

def postMRThread(script, String text, String projectId, String mrId, String credentialId) {
    if (logger == null) { logger = new Logger(script) }
    def requestBody = JsonOutput.toJson([body: text])
    logger.debug("HTTP request body: $requestBody")
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/discussions", credentialId, 'POST', requestBody)
    if (response.status == 201 || response.status == 200) {
        logger.info("New thread was posted")
    }
    else {
        logger.error("Can't post new thread! HTTP Status: ${response.status}, response: ${response.body}")
    }
}

def mergeInfo(script, String projectId, String mrId, String credentialId) {
    if (logger == null) { logger = new Logger(script) }
    def projectVars = getRepoVariables(script, projectId, credentialId)
    def approvedBy = getMergeApprovals(script, projectId, mrId, credentialId)
    def participants = getParticipants(script, projectId, mrId, credentialId)
    def reviewers
    def minimumApprovals
    def useParticipants
    def reason
    def partCheck = "SUCCESS"
    def minAppCheck = "SUCCESS"
    def revCheck = "SUCCESS"
    def enoughApprovals = true
    if (projectVars) {
        projectVars = projectVars.collectEntries { [(it.key): [value: it.value]] }
        reviewers = projectVars.default_reviewers ? projectVars.default_reviewers.value.tokenize(',') : ''
        minimumApprovals = projectVars.minimum_approvals ? projectVars.minimum_approvals.value.toInteger() : ''
        useParticipants = projectVars.all_participant_approval ? projectVars.all_participant_approval.value.toLowerCase() : ''
    }

    logger.debug("Minimum Approvals: ${minimumApprovals}, reviewers: ${reviewers}, participants: ${participants}, approved_by: ${approvedBy}")
    if (!useParticipants && !reviewers && !minimumApprovals) {
        reason = "***Did not find project vars***: all_participant_approval, minimum_approvals, default_reviewers. No checks performed"
    }

    if (!useParticipants || useParticipants == "false") {
        partCheck = "NOT_USED"
    }
    else if (useParticipants == 'true' && !participants.findAll { it != NX_TECH_USER }.every { it in approvedBy } ) {
        participants.removeAll(approvedBy)
        participants.remove(NX_TECH_USER)
        reason = "***Not all participants have approved the merge request***. Need approval from: ${participants}.<br></br>"
        partCheck = "FAIL"
        enoughApprovals = false
    }

    if (!reviewers) {
        revCheck = "NOT_USED"
    }
    else if (!reviewers.any { it in approvedBy } ) {
        if (enoughApprovals) {
            reason = "***None of the default reviewers are in the approved list.*** Project's reviewers list: ${reviewers}<br>"
        }
        else {
            reason = reason + "***None of the default reviewers are in the approved list.*** Project's reviewers list: ${reviewers}<br>"
        }
        enoughApprovals = false
        revCheck = "FAIL"
    }

    if (!minimumApprovals || minimumApprovals == 0 ) {
        minAppCheck = "NOT_USED"
    }
    else if (approvedBy.size() < minimumApprovals) {
        if (enoughApprovals) {
            reason = "***There are not enough approvals.*** Project's minimum approvals count: ${minimumApprovals}.<br>"
        }
        else {
            reason = reason + "***There are not enough approvals.*** Project's minimum approvals count: ${minimumApprovals}.<br>"
        }
        enoughApprovals = false
        minAppCheck = "FAIL"
    }
    if (partCheck == "FAIL" || revCheck == "FAIL" || minAppCheck == "FAIL") {
        reason = reason + "[Restart approval checks job](${script.env.BUILD_URL}rebuild/parameterized)"
    }
    if (reason) {
        postMRThread(script, reason, projectId, mrId, credentialId)
    }
    logger.debug("Enough approvals: ${enoughApprovals}, reason: ${reason}, partCheck: ${partCheck}, revCheck: ${revCheck}, minAppCheck: ${minAppCheck}")
    return ['enoughApprovals': enoughApprovals, 'reason': reason, 'partCheck': partCheck, 'revCheck': revCheck, 'minAppCheck': minAppCheck]
}

def calculateGitDiff (script, String gitStartTag, String gitEndTag, String projectId, String credentialId, String productMapping) {
    def comparison = compareTags(script, projectId, gitStartTag, gitEndTag, credentialId) ?: [diffs: [], commits: []]
    def diffs = comparison.diffs
    def discountPlanDiff = []
    def discountPlanAdditions = []
    def discountPlanSubtractions = []
    def formattedDiffs = diffs.collect { diff ->
        def insertions = diff.diff.count('\n+')
        def deletions = diff.diff.count('\n-')
        def changes = insertions + deletions
        def status = ''
        def discountPlanPath = "products/BIS/db/oracle/liquibase/1.0.0/DATA/DISCOUNTS/DISCOUNT_PLANS.csv"
        if (diff.deleted_file) {
            status = '(gone)'
        } else if (diff.new_file) {
            status = '(new)'
        } else if (diff.renamed_file) {
            status = '(renamed)'
        }
        if (diff.new_path == discountPlanPath && (diff.diff || diff.deleted_file || diff.new_file || diff.renamed_file)) {
            discountPlanDiff << "a/${diff.old_path}" + "\n" + "b/${diff.new_path}" + "\n" + diff.diff
            discountPlanAdditions.addAll(diff.diff.findAll(/\n\+.*/))
            discountPlanSubtractions.addAll(diff.diff.findAll(/\n\-.*/))
        }
        if (diff.diff || diff.deleted_file || diff.new_file || diff.renamed_file) {
            "${diff.new_path} | ${changes} (+${insertions} -${deletions}) ${status}"
        }
    }.findAll { it != null }
    def diffDirsAndFiles = diffs.collect { diff ->
        "${diff.new_path}"
    }
    def totalInsertions = diffs.sum { it.diff.count('\n+') }
    def totalDeletions = diffs.sum { it.diff.count('\n-') }
    def diffSummary = "${formattedDiffs.size()} files changed, ${totalInsertions} insertions(+), ${totalDeletions} deletions(-)"
    def formattedCommits  = "id,created_at,title,author_name\n"
    def commits = comparison.commits
    commits.each { commit ->
        def title = commit.title.contains(",") ? "\"${commit.title}\"" : commit.title
        formattedCommits += "${commit.id},${commit.created_at},${title},${commit.author_name}\n"
    }
    def productDirs = [:]
    productMapping.split('\n').each { line ->
        def parts = line.split(',', 2)
        def product = parts[0].trim()
        def dirs = parts[1].split(',').collect { it.trim() }
        productDirs[product] = dirs
    }
    def changedFilePaths = comparison.diffs.collect { it.new_path }
    def changedProducts = []
    productDirs.each { product, dirs ->
        if (dirs.any { dir -> changedFilePaths.any { filePath -> filePath.startsWith(dir) } }) {
            changedProducts << product
        }
    }
    changedProducts = changedProducts.join('\n')
    formattedDiffs = formattedDiffs.join('\n') + '\n' + diffSummary
    if (discountPlanDiff.isEmpty()) {
        discountPlanDiff = " "
        discountPlanAdditions = " "
        discountPlanSubtractions = " "
    }
    else {
        discountPlanAdditions = discountPlanAdditions.join('\n')
        discountPlanSubtractions = discountPlanSubtractions.join('\n')
    }
    diffDirsAndFiles = diffDirsAndFiles.join('\n')
    return ['formattedDiffs': formattedDiffs, 'formattedCommits': formattedCommits, 'diffDirsAndFiles': diffDirsAndFiles, 'changedProducts': changedProducts, 'discountPlanDiff': discountPlanDiff, 'discountPlanAdditions': discountPlanAdditions, 'discountPlanSubtractions': discountPlanSubtractions]
}

def getMrInfo(script, String projectId, String mrId, String credentialId) {
    if (logger == null) { logger = new Logger(script) }
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}", credentialId, 'GET', '')
    if (response.status == 200 && response.body) {
        def body = response.body instanceof Map ? (Map) response.body : [:]
        logger.info("Found details for MR !${mrId}. Head SHA is ${body.get('sha')}")
        return response.body
    } else {
        logger.error("Could not find details for MR !${mrId}. HTTP Status: ${response.status}, response: ${response.body}")
        return null
    }
}

def listProjectIssues(script, String projectId, String credentialId, Map filters = [:]) {
    def query = ['per_page=100']
    filters.each { key, value ->
        if (value != null && value.toString().trim()) {
            query << "${enc(key)}=${enc(value.toString())}"
        }
    }
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/issues?${query.join('&')}", credentialId, 'GET', '')
    return response.status == 200 && response.body instanceof List ? response.body : []
}

def createProjectIssue(script, String projectId, String credentialId, String title, String description, List labels = []) {
    if (logger == null) { logger = new Logger(script) }
    def requestBody = JsonOutput.toJson([
        title: title,
        description: description,
        labels: labels.findAll { it != null && it.toString().trim() }.join(',')
    ])
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/issues", credentialId, 'POST', requestBody)
    if (response.status in [200, 201]) {
        logger.info("GitLab issue created: ${response.body}")
        return response.body
    }
    script.error("Failed to create GitLab issue. HTTP Status: ${response.status}, response: ${response.body}")
}

def getMrChanges(script, String projectId, String mrId, String credentialId) {
    if (logger == null) { logger = new Logger(script) }
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/changes", credentialId, 'GET', '')
    if (response.status == 200 && response.body instanceof Map) {
        def changes = ((Map) response.body).get('changes')
        return changes instanceof List ? changes : []
    }
    logger.error("Could not get changes for MR !${mrId}. HTTP Status: ${response.status}, response: ${response.body}")
    return []
}

/**
 * Post an inline discussion (code comment) on a specific file+line of an MR diff.
 * Needs the MR diff refs (base/head/start sha) — get them from getMrInfo(...).diff_refs.
 */
def postInlineDiscussion(script, String projectId, String mrId, String credentialId,
                         String filePath, int lineNumber, String body,
                         String baseSha, String headSha, String startSha) {
    if (logger == null) { logger = new Logger(script) }
    def payload = [
        body: body,
        position: [
            base_sha     : baseSha,
            head_sha     : headSha,
            start_sha    : startSha,
            new_path     : filePath,
            new_line     : lineNumber,
            position_type: 'text'
        ]
    ]
    def requestBody = JsonOutput.toJson(payload)
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/discussions", credentialId, 'POST', requestBody)
    if (response.status == 201 || response.status == 200) {
        logger.info("Inline discussion posted on ${filePath}:${lineNumber}")
        return true
    }
    logger.error("Can't post inline discussion (${filePath}:${lineNumber})! HTTP ${response.status}: ${response.body}")
    return false
}
// --- MR automation helpers ---

// List open merge requests, optionally filtered by target branch or label.
// Returns the parsed array (empty list on error). Handles paging up to maxPages.
def listOpenMergeRequests(script, String projectId, String credentialId, Map filters = [:]) {
    if (logger == null) { logger = new Logger(script) }
    def query = ['state=opened', 'per_page=100']
    if (filters.targetBranch) { query << "target_branch=${enc(filters.targetBranch.toString())}" }
    if (filters.labels)       { query << "labels=${enc(filters.labels.toString())}" }
    def out = []
    def maxPages = (filters.maxPages ?: 5) as int
    for (int page = 1; page <= maxPages; page++) {
        def endpoint = "/projects/${enc(projectId)}/merge_requests?${(query + ["page=${page}"]).join('&')}"
        def response = gitlabRequest(script, endpoint, credentialId, 'GET', '')
        if (response.status != 200 || !(response.body instanceof List)) {
            break
        }
        out.addAll(response.body)
        if (response.body.size() < 100) {
            break
        }
    }
    return out
}

// Merge an MR. Returns true on success (200).
def mergeMergeRequest(script, String projectId, String mrId, String credentialId, boolean removeSourceBranch = true) {
    if (logger == null) { logger = new Logger(script) }
    def payload = JsonOutput.toJson([should_remove_source_branch: removeSourceBranch])
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/merge", credentialId, 'PUT', payload)
    if (response.status == 200) {
        logger.info("MR !${mrId} merged")
        return true
    }
    logger.warn("Could not merge MR !${mrId}: HTTP ${response.status}: ${response.body}")
    return false
}

// Trigger a server-side rebase of an MR onto its target. Returns true if accepted (202).
def rebaseMergeRequest(script, String projectId, String mrId, String credentialId) {
    if (logger == null) { logger = new Logger(script) }
    def response = gitlabRequest(script, "/projects/${enc(projectId)}/merge_requests/${enc(mrId)}/rebase", credentialId, 'PUT', '')
    if (response.status == 202) {
        logger.info("Rebase requested for MR !${mrId}")
        return true
    }
    logger.warn("Could not rebase MR !${mrId}: HTTP ${response.status}: ${response.body}")
    return false
}
