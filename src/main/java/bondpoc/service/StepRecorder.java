package bondpoc.service;

import bondpoc.api.ExceptionMessages;
import bondpoc.chain.TxResult;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/** Records named steps (with the transactions they sent and how long they took) so a client can follow progress. */
public class StepRecorder {

    public static class Step {
        public final String name;
        public volatile String status = "RUNNING";
        public volatile long durationMs;
        public volatile String error;
        /** Optional extra information about the step (e.g. the gas estimate), shown in the job progress. */
        public volatile Object details;
        public final List<TxResult> transactions = new CopyOnWriteArrayList<>();

        Step(String name) {
            this.name = name;
        }
    }

    public final List<Step> steps = new CopyOnWriteArrayList<>();
    private volatile Step current;

    public <T> T run(String name, Supplier<T> body) {
        Step step = new Step(name);
        steps.add(step);
        current = step;
        long start = System.currentTimeMillis();
        try {
            T result = body.get();
            step.status = "DONE";
            return result;
        } catch (RuntimeException e) {
            step.status = "FAILED";
            step.error = ExceptionMessages.causeOrSelfMessage(e);
            throw e;
        } finally {
            step.durationMs = System.currentTimeMillis() - start;
        }
    }

    public void run(String name, Runnable body) {
        run(name, () -> {
            body.run();
            return null;
        });
    }

    /** Attaches extra information to the step currently running. */
    public void details(Object details) {
        Step step = current;
        if (step != null) {
            step.details = details;
        }
    }

    /** Attaches a mined transaction to the step currently running and returns it. */
    public TxResult tx(TxResult tx) {
        Step step = current;
        if (step != null) {
            step.transactions.add(tx);
        }
        return tx;
    }
}
