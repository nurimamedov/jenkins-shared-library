// autoMergeHelper — Decides whether a labelled MR is safe to auto-merge
// and performs the merge. The gate logic (eligible/2) is pure so it can be unit-tested.

// Pure: given an MR's state, decide if it may be auto-merged.
// Returns [merge: boolean, reason: String]. minApprovals defaults to 2.
Map evaluate(Map mr, int minApprovals = 2) {
    def m = mr ?: [:]
    int approvals = (m.approvalsCount ?: 0) as int
    if (approvals < minApprovals) {
        return [merge: false, reason: "only ${approvals}/${minApprovals} approvals"]
    }
    if (m.hasConflicts) {
        return [merge: false, reason: 'has merge conflicts']
    }
    if (m.blockingDiscussionsResolved == false) {
        return [merge: false, reason: 'unresolved blocking discussions']
    }
    def status = (m.pipelineStatus ?: '').toString().toLowerCase()
    if (status != 'success') {
        return [merge: false, reason: "pipeline is '${status ?: 'unknown'}', not success"]
    }
    if (m.draft || m.workInProgress) {
        return [merge: false, reason: 'MR is a draft']
    }
    return [merge: true, reason: 'all checks green']
}

// Map a GitLab MR object + approvals payload into the flat shape evaluate() wants.
Map describe(Map gitlabMr, Integer approvalsCount) {
    def m = gitlabMr ?: [:]
    return [
        iid                        : m.iid,
        approvalsCount             : approvalsCount ?: 0,
        hasConflicts               : m.has_conflicts == true,
        blockingDiscussionsResolved: m.blocking_discussions_resolved != false,
        pipelineStatus             : (m.head_pipeline?.status ?: m.pipeline?.status ?: ''),
        draft                      : m.draft == true,
        workInProgress             : m.work_in_progress == true
    ]
}

// Live path: scan labelled open MRs and merge the eligible ones. Returns a summary list.
List run(script, String projectId, String credentialId, Map options = [:]) {
    def label = options.label ?: 'auto-merge'
    int minApprovals = (options.minApprovals ?: 2) as int
    boolean dryRun = options.dryRun == true
    def results = []
    def open = gitlabHelper.listOpenMergeRequests(script, projectId, credentialId, [labels: label])
    open.each { mr ->
        def iid = mr.iid?.toString()
        def approvalsResp = gitlabHelper.getMergeApprovals(script, projectId, iid, credentialId)
        def approvalsCount = (approvalsResp instanceof List) ? approvalsResp.size() : 0
        def decision = evaluate(describe(mr, approvalsCount), minApprovals)
        def entry = [iid: iid, title: mr.title, merged: false, reason: decision.reason]
        if (decision.merge && !dryRun) {
            entry.merged = gitlabHelper.mergeMergeRequest(script, projectId, iid, credentialId, true)
            if (!entry.merged) { entry.reason = 'merge API call failed' }
        }
        results << entry
        script.echo "MR !${iid}: ${decision.merge ? (dryRun ? 'WOULD MERGE' : (entry.merged ? 'MERGED' : 'MERGE FAILED')) : 'SKIP'} — ${entry.reason}"
    }
    return results
}

return this
