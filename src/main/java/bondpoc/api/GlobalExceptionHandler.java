package bondpoc.api;

import bondpoc.chain.ChainException;
import bondpoc.chain.TxOutcomeUnknownException;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> api(ApiException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ChainException.class)
    ResponseEntity<Map<String, String>> chain(ChainException e) {
        log.error("Chain error", e);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", ExceptionMessages.causeOrSelfMessage(e)));
    }

    /** Sent but not confirmed: not a failure, the client has to check the transaction (HTTP 504, not 502). */
    @ExceptionHandler(TxOutcomeUnknownException.class)
    ResponseEntity<Map<String, String>> outcomeUnknown(TxOutcomeUnknownException e) {
        log.error("Transaction not confirmed", e);
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(Map.of("error", e.getMessage(), "transactionHash", e.hash()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> validation(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "Malformed request body"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> other(Exception e) {
        if (e instanceof ErrorResponse springError) { // e.g. unknown URL (404) or wrong HTTP method (405): the client's mistake
            log.debug("Request rejected: {}", e.getMessage());
            return ResponseEntity.status(springError.getStatusCode())
                    .body(Map.of("error", ExceptionMessages.causeOrSelfMessage(e)));
        }
        log.error("Unhandled error", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", ExceptionMessages.causeOrSelfMessage(e)));
    }
}
