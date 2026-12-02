package bondpoc.service;

import bondpoc.api.ApiException;
import bondpoc.api.ExceptionMessages;
import bondpoc.dto.DeployRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Runs the deployment in the background: on a public chain it is ~25 transactions (several minutes), far longer
 * than an HTTP request should stay open. The client polls the job for per-step progress.
 */
@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    public static class Job {
        public final String id = UUID.randomUUID().toString();
        public final Instant startedAt = Instant.now();
        public volatile Instant finishedAt;
        public volatile String status = "RUNNING"; // RUNNING | SUCCEEDED | FAILED
        public volatile String error;
        public volatile DeploymentState result;
        public final List<StepRecorder.Step> steps;

        Job(StepRecorder rec) {
            this.steps = rec.steps;
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "deploy-job");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final DeploymentService deployment;
    private final OperationGuard guard;

    public JobService(DeploymentService deployment, OperationGuard guard) {
        this.deployment = deployment;
        this.guard = guard;
    }

    public Job startDeployment(DeployRequest req) {
        guard.acquire(); // 409 if something else is running
        StepRecorder rec = new StepRecorder();
        Job job = new Job(rec);
        jobs.put(job.id, job);
        try {
            executor.submit(() -> {
                try {
                    job.result = deployment.deploy(req, rec);
                    job.status = "SUCCEEDED";
                } catch (Exception e) {
                    log.error("Deployment job {} failed", job.id, e);
                    job.error = ExceptionMessages.causeOrSelfMessage(e);
                    job.status = "FAILED";
                } finally {
                    job.finishedAt = Instant.now();
                    guard.release();
                }
            });
        } catch (RuntimeException e) {
            guard.release();
            throw e;
        }
        return job;
    }

    public Job get(String id) {
        Job job = jobs.get(id);
        if (job == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Unknown job id " + id + " (jobs are kept in memory only)");
        }
        return job;
    }
}
