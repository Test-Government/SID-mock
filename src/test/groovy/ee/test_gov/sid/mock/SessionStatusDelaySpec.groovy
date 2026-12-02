package ee.test_gov.sid.mock

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import setup.RedisDependantSpecification

@MicronautTest
@Property(name = "sid-mock.delay", value = "2s")
class SessionStatusDelaySpec extends RedisDependantSpecification {
    @Inject
    @Client("/")
    HttpClient client

    def "status poll answers RUNNING after timeoutMs and COMPLETE once the delay has passed"() {
        given:
        def requestParameters = """
{
  "relyingPartyUUID" : "00000000-0000-0000-0000-000000000000",
  "relyingPartyName" : "DEMO"
}"""
        long initTime = System.currentTimeMillis()
        HttpResponse initSessionResponse = client.toBlocking().exchange(HttpRequest.POST(
                "/smart-id-rp/v2/certificatechoice/etsi/PNOEE-30303039914", requestParameters), Map<String, Object>)
        def sessionId = initSessionResponse.body().get("sessionID")

        when: "the poll's timeout ends before the delay"
        long pollStart = System.currentTimeMillis()
        HttpResponse runningResponse = client.toBlocking().exchange(HttpRequest.GET(
                "/smart-id-rp/v2/session/${sessionId}?timeoutMs=300"), Map<String, Object>)
        long pollTime = System.currentTimeMillis() - pollStart

        then:
        runningResponse.status == HttpStatus.OK
        runningResponse.body().get("state") == "RUNNING"
        pollTime >= 300
        pollTime < 1500

        when: "the delay ends before the poll's timeout"
        HttpResponse completeResponse = client.toBlocking().exchange(HttpRequest.GET(
                "/smart-id-rp/v2/session/${sessionId}?timeoutMs=8000"), Map<String, Object>)
        long sessionTime = System.currentTimeMillis() - initTime

        then:
        completeResponse.status == HttpStatus.OK
        completeResponse.body().get("state") == "COMPLETE"
        sessionTime >= 2000
        sessionTime < 6000

        when: "the session is polled again"
        pollStart = System.currentTimeMillis()
        HttpResponse repeatedResponse = client.toBlocking().exchange(HttpRequest.GET(
                "/smart-id-rp/v2/session/${sessionId}?timeoutMs=8000"), Map<String, Object>)
        pollTime = System.currentTimeMillis() - pollStart

        then:
        repeatedResponse.body().get("state") == "COMPLETE"
        pollTime < 1500
    }
}
