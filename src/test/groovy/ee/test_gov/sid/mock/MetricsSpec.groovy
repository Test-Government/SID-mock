package ee.test_gov.sid.mock

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import setup.RedisDependantSpecification

@MicronautTest
@Property(name = "sid-mock.delay", value = "2s")
class MetricsSpec extends RedisDependantSpecification {
    @Inject
    @Client("/")
    HttpClient client

    def "GET /prometheus serves the metrics the Test-Government mocks share"() {
        given: "a session, and a status poll that is still open"
        def sessionId = client.toBlocking().exchange(HttpRequest.POST(
                "/smart-id-rp/v2/certificatechoice/etsi/PNOEE-30303039914",
                '{"relyingPartyUUID":"00000000-0000-0000-0000-000000000000","relyingPartyName":"DEMO"}'),
                Map<String, Object>).body().get("sessionID")
        def poll = Thread.start {
            client.toBlocking().exchange(HttpRequest.GET("/smart-id-rp/v2/session/${sessionId}?timeoutMs=1500"), Map)
        }
        sleep(500)

        when: "after a collection: a gauge must not lose what it reads"
        System.gc()
        String during = scrape()

        then: "what the mock is holding"
        value(during, "mock_status_polls_open") == 1
        value(during, "mock_sessions_live") == 1

        and: "the process, under the names of the Prometheus client libraries"
        value(during, "process_cpu_seconds_total") > 0
        value(during, "process_resident_memory_bytes") > 0
        during.contains("jvm_gc_")
        during.contains("jvm_memory_used_bytes")

        when:
        poll.join()
        String after = scrape()

        then: "requests by method, route and status, as a histogram with the shared buckets"
        value(after, "mock_status_polls_open") == 0
        value(after, "http_server_requests_seconds_count", 'method="POST"', 'status="200"',
                'uri="/smart-id-rp/v2/certificatechoice/etsi/{identifier}"') == 1
        def poll200 = ['method="GET"', 'status="200"', 'uri="/smart-id-rp/v2/session/{sessionId}"'] as String[]
        value(after, "http_server_requests_seconds_count", poll200) == 1
        after.readLines().findAll { line -> line.startsWith("http_server_requests_seconds_bucket{") && poll200.every { line.contains(it) } }
                .collect { (it =~ /le="([^"]+)"/)[0][1] } ==
                ["0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5", "5.0", "10.0", "30.0", "60.0", "+Inf"]

        and: "the poll's wait is in its latency"
        value(after, "http_server_requests_seconds_bucket", poll200 + 'le="1.0"') == 0
        value(after, "http_server_requests_seconds_bucket", poll200 + 'le="2.5"') == 1

        and: "the route as a label, never the path that was asked for"
        !after.contains(sessionId.toString())

        and: "the store's commands without a histogram of their own"
        !after.contains("lettuce_command_completion_seconds_bucket")
    }

    private String scrape() {
        client.toBlocking().retrieve(HttpRequest.GET("/prometheus"))
    }

    // The value of the first sample of that name that has all the given labels.
    private static double value(String text, String name, String... labels) {
        String line = text.readLines().find { line ->
            (line.startsWith(name + " ") || line.startsWith(name + "{")) && labels.every { line.contains(it) }
        }
        assert line != null: "no sample ${name} ${labels}"
        line.substring(line.lastIndexOf(" ") + 1) as double
    }
}
