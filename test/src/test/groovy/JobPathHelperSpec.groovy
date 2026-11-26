import spock.lang.Specification
import spock.lang.Unroll

class JobPathHelperSpec extends Specification {
    def helper = new jobPathHelper()

    @Unroll
    def "resolve(#prefix, #canon, #legacy) == #expected"() {
        expect:
        helper.resolve(prefix, canon, legacy) == expected
        where:
        prefix         | canon       | legacy      || expected
        ''             | 'Publish/x' | 'x_legacy'  || 'Publish/x'
        null           | 'Publish/x' | null        || 'Publish/x'
        'ALPHA/Utils'    | 'build'     | 'legacy'    || 'ALPHA/Utils/build'
        'flatprefix'   | 'Publish/x' | 'x_legacy'  || 'flatprefix/x_legacy'
        'ALPHA/Utils/'   | 'build'     | null        || 'ALPHA/Utils/build'
        'flat'         | 'Publish/x' | null        || 'flat/Publish/x'
        'ALPHA/staging'  | 'Environment/installDockerCompose' | 'cloud/installDockerCompose' || 'ALPHA/staging/cloud/installDockerCompose'
        'BETA/staging'  | 'Environment/create_VM_cloud'      | 'cloud/create_VM_cloud'      || 'BETA/staging/cloud/create_VM_cloud'
        'ALPHA/Utils'    | 'build'     | 'legacy'    || 'ALPHA/Utils/build'
    }
}
