import spock.lang.Specification

class DownstreamGitHelperSpec extends Specification {

    def "commitForRepository selects the dedicated checkout revision"() {
        given:
        def helper = loadHelper()
        def buildResult = [
            rawBuild: [
                actions: [
                    [
                        remoteUrls: [
                            'https://gitlab.example.com/products/beta/beta_ci.git',
                            'https://gitlab.example.com/products/beta/beta_core.git'
                        ],
                        lastBuiltRevision: [sha1: [name: '1' * 40]]
                    ],
                    [
                        remoteUrls: ['ssh://git@gitlab.example.com:2222/products/beta/beta_core.git'],
                        lastBuiltRevision: [sha1: [name: '2' * 40]]
                    ],
                    [
                        remoteUrls: ['ssh://git@gitlab.example.com:2222/products/beta/beta_install.git'],
                        lastBuiltRevision: [sha1: [name: '3' * 40]]
                    ]
                ]
            ]
        ]

        expect:
        helper.commitForRepository(buildResult, 'products/beta/beta_core.git') == '2' * 40
    }

    def "commitForRepository returns empty when the dedicated checkout is unavailable"() {
        given:
        def helper = loadHelper()

        expect:
        helper.commitForRepository(null, 'products/beta/beta_core.git') == ''
        helper.commitForRepository([rawBuild: [actions: []]], 'products/beta/beta_core.git') == ''
    }

    private static Script loadHelper() {
        def candidates = [
            new File('../vars/downstreamGitHelper.groovy'),
            new File('vars/downstreamGitHelper.groovy')
        ].collect { it.canonicalFile }
        def helperFile = candidates.find { it.isFile() }
        assert helperFile != null
        return new GroovyShell().parse(helperFile)
    }
}
