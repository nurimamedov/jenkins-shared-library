// Test-only copy of autoMergeHelper pure logic.
static Map evaluate(Map mr, int minApprovals = 2) {
    def m = mr ?: [:]
    int approvals = (m.approvalsCount ?: 0) as int
    if (approvals < minApprovals) {
        return [merge: false, reason: "only ${approvals}/${minApprovals} approvals".toString()]
    }
    if (m.hasConflicts) {
        return [merge: false, reason: 'has merge conflicts']
    }
    if (m.blockingDiscussionsResolved == false) {
        return [merge: false, reason: 'unresolved blocking discussions']
    }
    def status = (m.pipelineStatus ?: '').toString().toLowerCase()
    if (status != 'success') {
        return [merge: false, reason: "pipeline is '${status ?: 'unknown'}', not success".toString()]
    }
    if (m.draft || m.workInProgress) {
        return [merge: false, reason: 'MR is a draft']
    }
    return [merge: true, reason: 'all checks green']
}

static Map describe(Map gitlabMr, Integer approvalsCount) {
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
