package bondpoc.api;

import static org.assertj.core.api.Assertions.assertThat;

import bondpoc.chain.ChainException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void chainErrorResponseUsesCauseMessage() {
        ResponseEntity<Map<String, String>> response = handler.chain(
                new ChainException("wrapped internal message", new IllegalStateException("cause message")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(response.getBody()).containsEntry("error", "cause message");
    }

    @Test
    void unexpectedErrorResponseUsesCauseMessage() {
        ResponseEntity<Map<String, String>> response = handler.other(
                new IllegalStateException("wrapped internal message", new IllegalArgumentException("cause message")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).containsEntry("error", "cause message");
    }
}
