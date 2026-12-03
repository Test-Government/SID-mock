package ee.test_gov.sid.mock.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import jakarta.inject.Singleton;

/**
 * Makes the timer of the HTTP requests the mock serves a histogram with the buckets of {@link MockMetrics#BUCKETS},
 * so that a latency quantile can be computed over several pods and several mocks. The timers of the store's
 * commands keep their count, sum and maximum and lose the histogram and quantiles Lettuce asks for: some
 * hundred lines per command and connection in every scrape.
 */
@Singleton
public class HistogramBuckets implements MeterFilter {
    @Override
    public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
        if (id.getName().startsWith("lettuce.")) {
            return DistributionStatisticConfig.builder().percentilesHistogram(false).percentiles().build().merge(config);
        }
        if (!id.getName().equals("http.server.requests")) {
            return config;
        }
        double[] nanos = new double[MockMetrics.BUCKETS.length];
        for (int i = 0; i < nanos.length; i++) {
            nanos[i] = MockMetrics.BUCKETS[i] * 1e9;
        }
        return DistributionStatisticConfig.builder().serviceLevelObjectives(nanos).build().merge(config);
    }
}
