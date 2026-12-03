package ee.test_gov.sid.mock

import com.sun.net.httpserver.HttpServer
import ee.test_gov.sid.mock.config.SidMockProperties
import ee.test_gov.sid.mock.data.DataProvider
import ee.test_gov.sid.mock.data.PkiCertificateProvider
import ee.test_gov.sid.mock.metrics.MockMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList

class PkiCertificateProviderSpec extends Specification {

    // What the PKI serves for a leaf: a PKCS#12 with one key entry, password "test" (too short for keytool).
    @Shared
    byte[] p12 = Files.createTempDirectory("pki-spec").resolve("leaf.p12").with { file ->
        Process keytool = [System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "1",
                           "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                           "-dname", "CN=TESTNUMBER, SERIALNUMBER=PNOEE-30303039914, C=EE",
                           "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", "keytool"].execute()
        assert keytool.waitFor() == 0
        KeyStore generated = KeyStore.getInstance("PKCS12")
        file.withInputStream { generated.load(it, "keytool".toCharArray()) }
        KeyStore keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry("1", generated.getKey("1", "keytool".toCharArray()), "test".toCharArray(),
                generated.getCertificateChain("1"))
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        keyStore.store(out, "test".toCharArray())
        out.toByteArray()
    }

    HttpServer pki
    List<String> requests = new CopyOnWriteArrayList<>()
    Set<String> issued = [] as Set

    def setup() {
        pki = HttpServer.create(new InetSocketAddress("localhost", 0), 0)
        pki.createContext("/") { exchange ->
            String request = "${exchange.requestMethod} ${exchange.requestURI}"
            requests << request
            def leaf = request =~ $/^GET /cas/community-eidq2024e/leaves/(\d{11})/(auth|sign)\.p12\?password=test&country=([A-Z]{2})$$/$
            def issue = request =~ $/^POST /cas/community-eidq2024e/leaves\?country=([A-Z]{2})$$/$
            byte[] body = new byte[0]
            int status = 404
            try {
                if (issue.matches()) {
                    def code = exchange.requestBody.text =~ /"code":"(\d{11})"/
                    if (code.find()) {
                        issued << "PNO${issue.group(1)}-${code.group(1)}".toString()
                        status = 201
                    } else {
                        status = 400
                    }
                } else if (leaf.matches() && "PNO${leaf.group(3)}-${leaf.group(1)}".toString() in issued) {
                    body = p12
                    status = 200
                }
            } catch (Exception e) {
                e.printStackTrace()
                status = 500
            }
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length)
            if (body.length > 0) {
                exchange.responseBody.write(body)
            }
            exchange.close()
        }
        pki.start()
    }

    def cleanup() {
        pki.stop(0)
    }

    def "disabled without sid-mock.pki-url"() {
        expect:
        !provider(pkiUrl).enabled

        where:
        pkiUrl << [null, "", " "]
    }

    def "issues an unknown identity once and keeps its certificate and key"() {
        given:
        PkiCertificateProvider provider = provider("http://localhost:${pki.address.port}/")

        when:
        PkiCertificateProvider.Leaf leaf = provider.getLeaf("PNOEE-30303039914", DataProvider.SessionType.SIGNING)

        then:
        provider.enabled
        requests == [
                "GET /cas/community-eidq2024e/leaves/30303039914/sign.p12?password=test&country=EE",
                "POST /cas/community-eidq2024e/leaves?country=EE",
                "GET /cas/community-eidq2024e/leaves/30303039914/sign.p12?password=test&country=EE"
        ]

        and: "the key belongs to the certificate"
        X509Certificate certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(leaf.certificate().decodeBase64())) as X509Certificate
        certificate.subjectX500Principal.toString().contains("PNOEE-30303039914")
        Signature signature = Signature.getInstance("SHA256withRSA")
        signature.initSign(leaf.privateKey())
        signature.update("data".bytes)
        Signature verification = Signature.getInstance("SHA256withRSA")
        verification.initVerify(certificate)
        verification.update("data".bytes)
        verification.verify(signature.sign())

        when: "the identity is used again"
        requests.clear()
        PkiCertificateProvider.Leaf again = provider.getLeaf("PNOEE-30303039914", DataProvider.SessionType.CERTIFICATE_CHOICE)

        then:
        again.is(leaf)
        requests.empty
    }

    def "#sessionType session of #identifier asks for the #type leaf of #code in #country"() {
        given:
        issued << "PNO${country}-${code}".toString()
        PkiCertificateProvider provider = provider("http://localhost:${pki.address.port}")

        when:
        provider.getLeaf(identifier, sessionType)

        then:
        requests == ["GET /cas/community-eidq2024e/leaves/${code}/${type}.p12?password=test&country=${country}".toString()]

        where:
        identifier           | sessionType                                 | country | code          | type
        "PNOEE-30303039914"  | DataProvider.SessionType.AUTHENTICATION     | "EE"    | "30303039914" | "auth"
        "PNOLT-30303039914"  | DataProvider.SessionType.SIGNING            | "LT"    | "30303039914" | "sign"
        "PNOLV-030303-10012" | DataProvider.SessionType.CERTIFICATE_CHOICE | "LV"    | "03030310012" | "sign"
    }

    def "issues an identity once when its auth and sign leaves are first asked for at the same time"() {
        given:
        PkiCertificateProvider provider = provider("http://localhost:${pki.address.port}")
        CountDownLatch start = new CountDownLatch(1)
        ExecutorService executor = Executors.newFixedThreadPool(2)

        when:
        List<Future<PkiCertificateProvider.Leaf>> leaves = [DataProvider.SessionType.AUTHENTICATION,
                                                           DataProvider.SessionType.SIGNING].collect { sessionType ->
            executor.submit({
                start.await()
                provider.getLeaf("PNOEE-30303039914", sessionType)
            } as Callable<PkiCertificateProvider.Leaf>)
        }
        start.countDown()
        leaves*.get(30, TimeUnit.SECONDS)

        then:
        requests.count { it.startsWith("POST ") } == 1

        cleanup:
        executor.shutdownNow()
    }

    def "fails when the PKI does not issue"() {
        given: "a personal code the PKI refuses (not 11 digits)"
        PkiCertificateProvider provider = provider("http://localhost:${pki.address.port}")

        when:
        provider.getLeaf("PNOBB-0303039903", DataProvider.SessionType.SIGNING)

        then:
        IllegalStateException e = thrown()
        e.message.contains("HTTP 400")
    }

    def "times every request to the PKI by operation and outcome"() {
        given:
        PkiCertificateProvider provider = provider("http://localhost:${pki.address.port}")

        when: "an identity is issued"
        provider.getLeaf("PNOEE-30303039914", DataProvider.SessionType.SIGNING)

        then: "two fetches, the first of them the PKI's 404, and one issue"
        pkiRequests("fetch", "success") == 2
        pkiRequests("issue", "success") == 1

        when: "the PKI refuses to issue"
        try {
            provider.getLeaf("PNOBB-0303039903", DataProvider.SessionType.SIGNING)
        } catch (IllegalStateException ignored) {
        }

        then:
        pkiRequests("fetch", "success") == 3
        pkiRequests("issue", "error") == 1

        when: "the PKI is gone"
        pki.stop(0)
        try {
            provider.getLeaf("PNOEE-30303039903", DataProvider.SessionType.SIGNING)
        } catch (IllegalStateException ignored) {
        }

        then:
        pkiRequests("fetch", "error") == 1
    }

    MeterRegistry registry = new SimpleMeterRegistry()

    private long pkiRequests(String operation, String outcome) {
        registry.find(MockMetrics.PKI_REQUESTS).tags("operation", operation, "outcome", outcome).timer()?.count() ?: 0
    }

    private PkiCertificateProvider provider(String pkiUrl) {
        return new PkiCertificateProvider(
                new SidMockProperties(Duration.ZERO, Duration.ofMinutes(1), false, false, pkiUrl),
                new MockMetrics(registry, null))
    }
}
