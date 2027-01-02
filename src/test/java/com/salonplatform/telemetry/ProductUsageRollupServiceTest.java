package com.salonplatform.telemetry;

import com.salonplatform.config.ProductTelemetryProperties;
import com.salonplatform.config.ProductTelemetrySchemaPatch;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Regression for the prod "Product usage rollup failed ... bad SQL grammar" warning: the PostgreSQL JDBC driver
 * cannot bind {@link java.time.Instant} through {@code setObject} (SQLState 07006, which Spring reports as
 * BadSqlGrammarException). Timestamp parameters must be bound as {@link Timestamp}.
 */
class ProductUsageRollupServiceTest {

    /** Records every JdbcTemplate.update(sql, args...) call; returns 0 rows. */
    private static final class RecordingJdbc {
        final List<String> sql = new ArrayList<>();
        final List<Object[]> args = new ArrayList<>();
        final JdbcTemplate template = mock(JdbcTemplate.class, this::record);

        private Object record(InvocationOnMock inv) {
            if ("update".equals(inv.getMethod().getName()) && inv.getArguments().length > 0) {
                Object[] all = inv.getArguments();
                sql.add((String) all[0]);
                args.add(java.util.Arrays.copyOfRange(all, 1, all.length));
                return 0;
            }
            return null;
        }
    }

    private static ProductUsageRollupService service(RecordingJdbc jdbc) {
        ProductTelemetryProperties props = new ProductTelemetryProperties();
        props.setEnabled(true);
        props.setRetentionDays(90);
        return new ProductUsageRollupService(props, jdbc.template, mock(ProductTelemetrySchemaPatch.class));
    }

    @Test
    void rollupDayBindsTimestampsNotInstants() {
        RecordingJdbc jdbc = new RecordingJdbc();

        service(jdbc).rollupDay(LocalDate.of(2026, 9, 9));

        int inserts = 0;
        for (int i = 0; i < jdbc.sql.size(); i++) {
            if (!jdbc.sql.get(i).contains("FROM product_events")) {
                continue;
            }
            inserts++;
            for (Object arg : jdbc.args.get(i)) {
                assertFalse(arg instanceof Instant,
                        "PostgreSQL driver cannot bind java.time.Instant; use Timestamp.from(...) in: " + jdbc.sql.get(i));
            }
        }
        assertEquals(3, inserts, "tenant, tenant_feature and user rollup inserts should all run");
    }

    @Test
    void rollupDayUsesHalfOpenUtcDayWindow() {
        RecordingJdbc jdbc = new RecordingJdbc();

        service(jdbc).rollupDay(LocalDate.of(2026, 9, 9));

        int idx = indexOfSql(jdbc, "INSERT INTO usage_daily_tenant (");
        Object[] a = jdbc.args.get(idx);
        assertEquals(3, a.length);
        assertEquals(Timestamp.from(Instant.parse("2026-09-09T00:00:00Z")), a[1]);
        assertEquals(Timestamp.from(Instant.parse("2026-09-10T00:00:00Z")), a[2]);
    }

    @Test
    void purgeBindsTimestampNotInstant() {
        RecordingJdbc jdbc = new RecordingJdbc();

        service(jdbc).purgeOldRawEvents();

        int idx = indexOfSql(jdbc, "DELETE FROM product_events");
        Object[] a = jdbc.args.get(idx);
        assertEquals(1, a.length);
        assertTrue(a[0] instanceof Timestamp, "cutoff must be a java.sql.Timestamp, was " + a[0].getClass());
    }

    /**
     * Prod showed "duplicate key value violates unique constraint usage_daily_tenant_pkey": rollupDay is DELETE-then-INSERT,
     * and the ingest flush, hourly job and startup bootstraps call it concurrently for the same dates.
     */
    @Test
    void concurrentRollupDaysNeverOverlap() throws Exception {
        java.util.concurrent.atomic.AtomicInteger inside = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxInside = new java.util.concurrent.atomic.AtomicInteger();
        JdbcTemplate template = mock(JdbcTemplate.class, inv -> {
            if ("update".equals(inv.getMethod().getName()) && ((String) inv.getArguments()[0]).startsWith("DELETE FROM usage_daily_tenant ")) {
                int now = inside.incrementAndGet();
                maxInside.accumulateAndGet(now, Math::max);
                Thread.sleep(30); // widen the race window
                inside.decrementAndGet();
            }
            return 0;
        });
        ProductTelemetryProperties props = new ProductTelemetryProperties();
        ProductUsageRollupService svc = new ProductUsageRollupService(props, template, mock(ProductTelemetrySchemaPatch.class));

        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> svc.rollupDay(LocalDate.of(2026, 9, 9))));
        }
        for (var f : futures) {
            f.get();
        }
        pool.shutdown();

        assertEquals(1, maxInside.get(), "two rollupDay executions overlapped");
    }

    private static int indexOfSql(RecordingJdbc jdbc, String fragment) {
        for (int i = 0; i < jdbc.sql.size(); i++) {
            if (jdbc.sql.get(i).contains(fragment)) {
                return i;
            }
        }
        throw new AssertionError("no update call containing: " + fragment);
    }
}
