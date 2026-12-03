package ee.test_gov.sid.mock.metrics;

import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micronaut.context.BeanProvider;
import io.micronaut.context.annotation.Context;
import io.micronaut.core.annotation.Nullable;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The mock's own meters, under the names the Test-Government mocks share (README, "Metrics"): what the mock
 * is holding, its calls to the PKI, and the process figures that Micrometer's JVM binders do not give under
 * the names of the Prometheus client libraries.
 */
@Context
public class MockMetrics {
    /** Bucket bounds, in seconds, of every latency histogram of the mock. */
    public static final double[] BUCKETS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60};
    public static final String PKI_REQUESTS = "mock.pki.requests";

    private static final Duration STORE_TIMEOUT = Duration.ofSeconds(1);
    private static final Path PROCESS_STATUS = Path.of("/proc/self/status");

    private final MeterRegistry registry;
    private final AtomicInteger openStatusPolls = new AtomicInteger();

    public MockMetrics(MeterRegistry registry, @Nullable BeanProvider<StatefulRedisConnection<String, String>> store) {
        this.registry = registry;
        Gauge.builder("mock.status.polls.open", openStatusPolls, AtomicInteger::get)
                .description("Status polls that wait on the timer for their session's delay or their own timeoutMs")
                .register(registry);
        if (store != null) {
            Gauge.builder("mock.sessions.live", store, MockMetrics::keysInStore)
                    .description("Keys in the session store's database: the sessions that have not expired")
                    // A gauge holds its object weakly by default, and nothing else holds this provider.
                    .strongReference(true)
                    .register(registry);
        }
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            FunctionCounter.builder("process.cpu.seconds", os, bean -> bean.getProcessCpuTime() / 1e9)
                    .description("User and system CPU time the process has used, in seconds")
                    .register(registry);
        }
        if (Files.isReadable(PROCESS_STATUS)) {
            Gauge.builder("process.resident.memory.bytes", MockMetrics::residentMemory)
                    .description("Resident memory of the process, in bytes")
                    .register(registry);
        }
    }

    public void statusPollOpened() {
        openStatusPolls.incrementAndGet();
    }

    public void statusPollClosed() {
        openStatusPolls.decrementAndGet();
    }

    /**
     * One request to the PKI.
     *
     * @param operation what the request does: fetch, issue
     * @param outcome   success, error or timeout
     */
    public void pkiRequest(String operation, String outcome, long nanos) {
        Timer.builder(PKI_REQUESTS)
                .description("Requests the mock makes to ee-eid-test-pki")
                .tag("operation", operation)
                .tag("outcome", outcome)
                .serviceLevelObjectives(bucketDurations())
                .register(registry)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    public static Duration[] bucketDurations() {
        Duration[] durations = new Duration[BUCKETS.length];
        for (int i = 0; i < BUCKETS.length; i++) {
            durations[i] = Duration.ofNanos(Math.round(BUCKETS[i] * 1e9));
        }
        return durations;
    }

    // One DBSIZE per scrape, on the connection the mock uses (opened by whoever asks first). A store that
    // does not answer within a second gives no value, not a late scrape.
    private static double keysInStore(BeanProvider<StatefulRedisConnection<String, String>> store) {
        try {
            return store.get().async().dbsize().get(STORE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Double.NaN;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private static double residentMemory() {
        try {
            for (String line : Files.readAllLines(PROCESS_STATUS)) {
                if (line.startsWith("VmRSS:")) {
                    return Long.parseLong(line.replaceAll("\\D", "")) * 1024.0;
                }
            }
        } catch (Exception e) {
            // no figure
        }
        return Double.NaN;
    }
}
