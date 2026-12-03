package ee.test_gov.sid.mock.data;

import ee.test_gov.sid.mock.config.SidMockProperties;
import ee.test_gov.sid.mock.metrics.MockMetrics;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.time.Duration;
import java.util.Base64;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * User certificates and keys from the <a href="https://github.com/Test-Government/ee-eid-test-pki">ee-eid-test-pki</a>
 * management API instead of the embedded keystores. Enabled by {@code sid-mock.pki-url}. On the first use of an
 * identity its leaf is fetched as PKCS#12 (issued first when the PKI does not have it) and kept for the life of
 * the process, as smart-id-mock (the v3 mock) does.
 */
@Slf4j
@Singleton
public class PkiCertificateProvider {
    private static final String ISSUING_CA = "community-eidq2024e";
    private static final String P12_PASSWORD = "test";
    private static final String FETCH = "fetch";
    private static final String ISSUE = "issue";
    private static final Pattern IDENTIFIER = Pattern.compile("^PNO(?<country>[A-Z]{2})-(?<code>.+)$");

    public record Leaf(String certificate, PrivateKey privateKey) {
    }

    private final String baseUrl;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    // Issuing generates two keys (RSA-6144 for this CA), which takes the PKI seconds.
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final Map<String, Leaf> leaves = new ConcurrentHashMap<>();
    private final Map<String, Object> identityLocks = new ConcurrentHashMap<>();

    private final MockMetrics metrics;

    public PkiCertificateProvider(SidMockProperties sidMockProperties, MockMetrics metrics) {
        this.metrics = metrics;
        String pkiUrl = sidMockProperties.pkiUrl();
        this.baseUrl = pkiUrl == null || pkiUrl.isBlank() ? null : pkiUrl.replaceAll("/+$", "");
        if (isEnabled()) {
            log.info("User certificates and keys come from ee-eid-test-pki at '{}', CA '{}'", baseUrl, ISSUING_CA);
        }
    }

    public boolean isEnabled() {
        return baseUrl != null;
    }

    public Leaf getLeaf(String identifier, DataProvider.SessionType sessionType) {
        Matcher matcher = IDENTIFIER.matcher(identifier);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Not a PNO<country>-<code> identifier: " + identifier);
        }
        String country = matcher.group("country");
        // The PKI takes the personal code as 11 digits (PNOLV-010404-29990 -> 01040429990).
        String code = matcher.group("code").replaceAll("\\D", "");
        String type = sessionType == DataProvider.SessionType.AUTHENTICATION ? "auth" : "sign";
        String identity = country + "/" + code;
        String key = identity + "/" + type;
        Leaf known = leaves.get(key);
        if (known != null) {
            return known;
        }
        // One fetch-or-issue at a time per identity: issuing again would replace the leaf already kept for the other type.
        synchronized (identityLocks.computeIfAbsent(identity, k -> new Object())) {
            known = leaves.get(key);
            if (known != null) {
                return known;
            }
            String p12Uri = baseUrl + "/cas/" + ISSUING_CA + "/leaves/" + code + "/" + type + ".p12?password="
                    + P12_PASSWORD + "&country=" + country;
            HttpRequest get = HttpRequest.newBuilder(URI.create(p12Uri)).timeout(REQUEST_TIMEOUT).GET().build();
            HttpResponse<byte[]> p12 = send(get, FETCH);
            if (p12.statusCode() == 404) {
                issue(country, code);
                p12 = send(get, FETCH);
            }
            if (p12.statusCode() != 200) {
                throw new IllegalStateException("ee-eid-test-pki answered HTTP " + p12.statusCode() + " for the "
                        + type + " PKCS#12 of " + identifier);
            }
            Leaf leaf = load(p12.body());
            leaves.put(key, leaf);
            return leaf;
        }
    }

    private void issue(String country, String code) {
        log.info("Issuing auth and sign certificates for 'PNO{}-{}' through ee-eid-test-pki", country, code);
        String body = "{\"code\":\"" + code + "\",\"surname\":\"TESTNUMBER\",\"given\":\"OK\",\"type\":\"both\"}";
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/cas/" + ISSUING_CA + "/leaves?country=" + country))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        int status = send(request, ISSUE).statusCode();
        if (status != 201 && status != 200) {
            throw new IllegalStateException("ee-eid-test-pki answered HTTP " + status + " to issuing PNO"
                    + country + "-" + code);
        }
    }

    // Every request to the PKI is timed, under the operation it performs and how it ended: "success" is an
    // answer the mock goes on with (for a fetch also 404, the PKI's "not issued yet"), "timeout" a request
    // that ran into CONNECT_TIMEOUT or REQUEST_TIMEOUT, "error" any other answer or failure.
    private HttpResponse<byte[]> send(HttpRequest request, String operation) {
        long start = System.nanoTime();
        String outcome = "error";
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status == 200 || (status == 201 && operation.equals(ISSUE)) || (status == 404 && operation.equals(FETCH))) {
                outcome = "success";
            }
            return response;
        } catch (HttpTimeoutException e) {
            outcome = "timeout";
            throw new IllegalStateException("ee-eid-test-pki request timed out: " + request.uri(), e);
        } catch (IOException e) {
            throw new IllegalStateException("ee-eid-test-pki request failed: " + request.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ee-eid-test-pki request interrupted: " + request.uri(), e);
        } finally {
            metrics.pkiRequest(operation, outcome, System.nanoTime() - start);
        }
    }

    private static Leaf load(byte[] p12) {
        try {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(new ByteArrayInputStream(p12), P12_PASSWORD.toCharArray());
            Enumeration<String> aliases = keyStore.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (keyStore.isKeyEntry(alias)) {
                    return new Leaf(
                            Base64.getEncoder().encodeToString(keyStore.getCertificate(alias).getEncoded()),
                            (PrivateKey) keyStore.getKey(alias, P12_PASSWORD.toCharArray()));
                }
            }
            throw new IllegalStateException("PKCS#12 from ee-eid-test-pki contains no key entry");
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Unable to load PKCS#12 from ee-eid-test-pki", e);
        }
    }
}
