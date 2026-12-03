package bondpoc.reconcile;

import bondpoc.config.AppProperties;
import bondpoc.config.ReconcileProperties;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Runs the reconciliation shortly after startup and then every app.reconcile.interval-ms (default one hour). */
@Component
public class ReconcileScheduler {
    private static final Logger log = LoggerFactory.getLogger(ReconcileScheduler.class);

    private final ReconcileProperties properties;
    private final AppProperties appProperties;
    private final ReconcileService service;
    private final AtomicBoolean first = new AtomicBoolean(true);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "reconcile");
        thread.setDaemon(true);
        return thread;
    });

    public ReconcileScheduler(ReconcileProperties properties, AppProperties appProperties, ReconcileService service) {
        this.properties = properties;
        this.appProperties = appProperties;
        this.service = service;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String rpcUrl = appProperties.chain().rpcUrl();
        if (!properties.enabled() || rpcUrl == null || rpcUrl.isBlank()) {
            log.info("Reconciliation not scheduled ({})", properties.enabled() ? "EVM_RPC_URL is not configured" : "disabled");
            return;
        }
        log.info("Reconciliation scheduled: first run in {} ms, then every {} ms", properties.initialDelayMs(), properties.intervalMs());
        scheduler.scheduleWithFixedDelay(this::runOnce, properties.initialDelayMs(), properties.intervalMs(), TimeUnit.MILLISECONDS);
    }

    void runOnce() {
        try {
            ReconcileService.Result result = service.run(first.getAndSet(false) ? "STARTUP" : "SCHEDULED");
            log.info("Reconciliation {}: {} chain deal(s), {} saved, {} repaired{}", result.status(), result.chainDeals(),
                    result.localDeals(), result.repaired(), result.message() == null ? "" : " - " + result.message());
        } catch (Exception e) {
            log.warn("Reconciliation run failed: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
    }
}
