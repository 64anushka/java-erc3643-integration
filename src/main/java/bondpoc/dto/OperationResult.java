package bondpoc.dto;

import bondpoc.service.StepRecorder;
import java.util.List;
import java.util.Map;

/** Result of a synchronous operation (mint / settlement): what was done, the transactions, and key balances. */
public record OperationResult(String summary, Map<String, Object> details, List<StepRecorder.Step> steps) {}
