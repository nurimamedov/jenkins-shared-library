import spock.lang.Specification

class CloudQuotaHelperSpec extends Specification {

    def helper = new cloudQuotaHelper()

    def "parseQuotasJson extracts available capacity from cloudcli quotas output"() {
        given:
        def text = '''
        [
          {"name":"vcpus","limit":180,"used":104,"available":76},
          {"name":"ram","limit":720.0,"used":584.0,"available":136.0},
          {"name":"storage","limit":2500.0,"used":567.0,"available":1933.0}
        ]
        '''

        when:
        def result = helper.parseQuotasJson(text)

        then:
        result.availableVcpus == 76
        result.availableRamGb == 136
        result.availableVolumeGb == 1933
    }

    def "parsePositiveInt floors decimals and never returns negative values"() {
        expect:
        helper.parsePositiveInt('136.9', 0) == 136
        helper.parsePositiveInt('-1', 7) == 0
        helper.parsePositiveInt('bad', 7) == 7
    }

    def "parseUsageInstancesJson accepts a list payload from cloud usage"() {
        given:
        def text = '''
        [
          {"name":"srv8-a","service_name":"positivetests.ITests_5451","owner":"ci-owner","ram":32},
          {"name":"srv8-b","service_name":"qa-weekly-1131","owner":"qa","ram":32}
        ]
        '''

        when:
        def result = helper.parseUsageInstancesJson(text)

        then:
        result.size() == 2
        result[0].service_name == 'positivetests.ITests_5451'
        result[1].ram == 32
    }

    def "parseUsageInstancesJson accepts wrapped usage arrays"() {
        given:
        def text = '{"instances":[{"name":"srv8-a","ram":24}]}'

        expect:
        helper.parseUsageInstancesJson(text)*.name == ['srv8-a']
    }
}
