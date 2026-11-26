import spock.lang.Specification

class BuildMetricsHelperSpec extends Specification {
    def bm = new buildMetricsHelper()

    def "percentile picks the nearest-rank value"() {
        expect:
        bm.percentile([10, 20, 30, 40, 50], 95) == 50d
        bm.percentile([10, 20, 30, 40, 50], 50) == 30d
        bm.percentile([], 95) == 0d
        bm.percentile([42], 95) == 42d
    }
    def "regression needs enough samples and a duration above P95*factor"() {
        given:
        def hist = [100, 100, 100, 100, 100, 100, 100, 100, 100, 100]
        expect:
        bm.isRegression(hist, 200, 1.3)      // 200 > 100*1.3
        !bm.isRegression(hist, 120, 1.3)     // 120 < 130
        !bm.isRegression([100, 100], 999, 1.3)   // too few samples
        !bm.isRegression(null, 999, 1.3)
    }
}
