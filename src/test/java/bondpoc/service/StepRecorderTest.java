package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class StepRecorderTest {
    @Test
    void recordsOnlyCauseMessageForWrappedStepFailure() {
        StepRecorder recorder = new StepRecorder();
        RuntimeException failure = new RuntimeException("wrapped internal message",
                new IllegalStateException("cause message"));

        assertThatThrownBy(() -> recorder.run("example step", () -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(recorder.steps.getFirst().error).isEqualTo("cause message");
    }
}
