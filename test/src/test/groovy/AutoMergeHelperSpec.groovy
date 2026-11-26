import spock.lang.Specification

class AutoMergeHelperSpec extends Specification {
    def am = new autoMergeHelper()

    def "merges only when approvals, no conflicts, resolved discussions and green pipeline"() {
        expect:
        am.evaluate([approvalsCount: 2, hasConflicts: false, blockingDiscussionsResolved: true, pipelineStatus: 'success']).merge
    }

    def "blocks on each failing condition"() {
        expect:
        !am.evaluate([approvalsCount: 1, pipelineStatus: 'success']).merge
        !am.evaluate([approvalsCount: 2, hasConflicts: true, pipelineStatus: 'success']).merge
        !am.evaluate([approvalsCount: 2, blockingDiscussionsResolved: false, pipelineStatus: 'success']).merge
        !am.evaluate([approvalsCount: 2, pipelineStatus: 'running']).merge
        !am.evaluate([approvalsCount: 2, pipelineStatus: 'success', draft: true]).merge
    }

    def "describe maps a raw GitLab MR into the flat shape"() {
        when:
        def d = am.describe([iid: 7, has_conflicts: false, blocking_discussions_resolved: true, head_pipeline: [status: 'success']], 3)
        then:
        d.iid == 7
        d.approvalsCount == 3
        !d.hasConflicts
        d.blockingDiscussionsResolved
        d.pipelineStatus == 'success'
        and:
        am.evaluate(d).merge
    }

    def "minApprovals is configurable"() {
        expect:
        am.evaluate([approvalsCount: 1, pipelineStatus: 'success', hasConflicts: false], 1).merge
    }
}
