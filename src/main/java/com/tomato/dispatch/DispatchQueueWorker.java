package com.tomato.dispatch;

import com.tomato.common.DomainEvents;
import com.tomato.config.AppProperties;
import com.tomato.location.RiderSpatialIndex;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable async dispatch worker driven by the `dispatch_jobs` outbox queue.
 * Uses `FOR UPDATE SKIP LOCKED` on PostgreSQL (and `FOR UPDATE` on H2) so multiple
 * worker threads/instances never claim the same job simultaneously.
 * Dispatch NEVER executes inside the HTTP request thread.
 */
@Component
public class DispatchQueueWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchQueueWorker.class);

    private final DispatchService dispatchService;
    private final RiderSpatialIndex spatialIndex;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final AppProperties properties;
    private final ExecutorService executor;
    private final String workerId;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public DispatchQueueWorker(DispatchService dispatchService,
                               RiderSpatialIndex spatialIndex,
                               JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager transactionManager,
                               AppProperties properties) {
        this.dispatchService = dispatchService;
        this.spatialIndex = spatialIndex;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.properties = properties;
        int threads = Math.max(1, properties.dispatch().workerThreads());
        this.executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r);
            t.setName("dispatch-worker-" + t.threadId());
            t.setDaemon(true);
            return t;
        });
        this.workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
    public void onDispatchRequested(DomainEvents.DispatchRequestedEvent event) {
        if (!properties.dispatch().enabled() || shuttingDown.get()) {
            return;
        }
        executor.submit(this::drainOnce);
    }

    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:250}")
    public void scheduledPoll() {
        if (!properties.dispatch().enabled() || shuttingDown.get()) {
            return;
        }
        drainOnce();
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-sweep-interval-ms:1000}")
    public void scheduledExpirySweep() {
        if (!properties.dispatch().enabled() || shuttingDown.get()) {
            return;
        }
        try {
            dispatchService.expireOverdueOffers();
        } catch (Exception ex) {
            log.error("Offer expiry sweep failed", ex);
        }
    }

    public int drainOnce() {
        if (!draining.compareAndSet(false, true)) {
            return 0;
        }
        List<UUID> claimed;
        try {
            claimed = claimBatch();
        } finally {
            draining.set(false);
        }
        if (claimed.isEmpty()) {
            return 0;
        }
        for (UUID jobId : claimed) {
            executor.submit(() -> {
                try {
                    dispatchService.processClaimedJob(jobId);
                } catch (Exception ex) {
                    log.error("Dispatch job {} failed unexpectedly", jobId, ex);
                    releaseJobOnFailure(jobId, ex.getMessage());
                }
            });
        }
        return claimed.size();
    }

    private List<UUID> claimBatch() {
        int batchSize = Math.max(1, properties.dispatch().batchSize());
        try {
            return txTemplate.execute(status -> {
                Instant now = Instant.now();
                // Reclaim any job orphaned by a crashed worker node (>60s in PROCESSING)
                jdbcTemplate.update(
                        """
                        UPDATE dispatch_jobs
                        SET status = 'PENDING', locked_at = NULL, locked_by = NULL, updated_at = ?
                        WHERE status = 'PROCESSING' AND locked_at < ?
                        """,
                        Timestamp.from(now), Timestamp.from(now.minusSeconds(60))
                );
                String selectSql = spatialIndex.isPostgres()
                        ? """
                          SELECT id FROM dispatch_jobs
                          WHERE status = 'PENDING' AND next_run_at <= ?
                          ORDER BY next_run_at ASC
                          LIMIT ?
                          FOR UPDATE SKIP LOCKED
                          """
                        : """
                          SELECT id FROM dispatch_jobs
                          WHERE status = 'PENDING' AND next_run_at <= ?
                          ORDER BY next_run_at ASC
                          LIMIT ?
                          FOR UPDATE
                          """;
                List<UUID> ids = jdbcTemplate.query(
                        selectSql,
                        (rs, rowNum) -> rs.getObject("id", UUID.class),
                        Timestamp.from(now), batchSize
                );
                for (UUID id : ids) {
                    jdbcTemplate.update(
                            """
                            UPDATE dispatch_jobs
                            SET status = 'PROCESSING', locked_at = ?, locked_by = ?, updated_at = ?
                            WHERE id = ?
                            """,
                            Timestamp.from(now), workerId, Timestamp.from(now), id
                    );
                }
                return ids;
            });
        } catch (Exception ex) {
            log.debug("Dispatch claim batch skipped: {}", ex.getMessage());
            return List.of();
        }
    }

    private void releaseJobOnFailure(UUID jobId, String message) {
        try {
            Instant now = Instant.now();
            String truncated = message == null ? "unknown error" : message.substring(0, Math.min(message.length(), 450));
            jdbcTemplate.update(
                    """
                    UPDATE dispatch_jobs
                    SET status = 'PENDING', locked_at = NULL, locked_by = NULL, last_error = ?,
                        next_run_at = ?, updated_at = ?
                    WHERE id = ? AND status = 'PROCESSING'
                    """,
                    truncated,
                    Timestamp.from(now.plusSeconds(properties.dispatch().retryDelaySeconds())),
                    Timestamp.from(now),
                    jobId
            );
        } catch (Exception ex) {
            log.warn("Failed to release dispatch job {}: {}", jobId, ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown.set(true);
        executor.shutdownNow();
    }
}
