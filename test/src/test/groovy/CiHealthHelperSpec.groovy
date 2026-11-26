import spock.lang.Specification

class CiHealthHelperSpec extends Specification {
    def h = new ciHealthHelper()
    long now = 10_000_000_000L

    def "heartbeat older than maxAgeHours is stale"() {
        expect:
        h.isStale(now - (3 * 3600000L), now, 2)     // 3h old, max 2h -> stale
        !h.isStale(now - (1 * 3600000L), now, 2)    // 1h old -> fresh
        h.isStale(0L, now, 2)                        // never beaten -> stale
    }
    def "stage running longer than maxMinutes is stuck"() {
        expect:
        h.isStuck(now - (40 * 60000L), now, 30)     // 40min -> stuck
        !h.isStuck(now - (10 * 60000L), now, 30)    // 10min -> ok
        !h.isStuck(0L, now, 30)                      // no start -> not stuck
    }

    def "ttlWarningDue when a stand expires within the warning window"() {
        expect:
        h.ttlWarningDue(now + (30 * 60000L), now, 1)     // 30min left, warn 1h -> due
        !h.ttlWarningDue(now + (3 * 3600000L), now, 1)   // 3h left -> not yet
        !h.ttlWarningDue(now - 1000L, now, 1)            // already expired -> no
        !h.ttlWarningDue(0L, now, 1)                     // unknown expiry -> no
    }
}
