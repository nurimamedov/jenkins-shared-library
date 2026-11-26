import spock.lang.Specification

class ProductDriftGitSpec extends Specification {

    def helper = new productDriftGit()

    def "parseFirstParentLog keeps merge and direct changes"() {
        given:
        def log = [
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t1721055000\t1111111111111111111111111111111111111111 2222222222222222222222222222222222222222\tMerge branch 'feature/1.15.x/BETA-1234'",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t1721054000\t1111111111111111111111111111111111111111\tMerge wording in documentation"
        ].join('\n')

        when:
        def changes = helper.parseFirstParentLog(log)

        then:
        changes.size() == 2
        changes[0].kind == 'merge'
        changes[0].sourceBranch == 'feature/1.15.x/BETA-1234'
        changes[0].committedAtUtc == '2024-07-15T14:50:00Z'
        changes[1].kind == 'direct'
        !changes[1].containsKey('sourceBranch')
        helper.parentCount('') == 0
        helper.parentCount('1111111111111111111111111111111111111111') == 1
        helper.parentCount('1111111111111111111111111111111111111111 2222222222222222222222222222222222222222') == 2
    }

    def "parseLeftRightCount maps ahead and behind independently"() {
        expect:
        helper.parseLeftRightCount('2\t7') == [ahead: 2, behind: 7]
        helper.parseLeftRightCount('') == [ahead: 0, behind: 0]
        helper.comparisonStatus(0, 0) == 'current'
        helper.comparisonStatus(0, 7) == 'behind'
        helper.comparisonStatus(2, 7) == 'diverged'
    }

    def "epoch conversion avoids Jenkins sandbox blocked Instant call"() {
        given:
        def source = new File('../vars/productDriftGit.groovy').text

        expect:
        !source.contains('Instant.ofEpochSecond')
        helper.epochUtc('1721055000') == '2024-07-15T14:50:00Z'
    }
}
