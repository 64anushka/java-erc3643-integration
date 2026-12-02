package bondpoc.api;

public final class ExceptionMessages {
    private ExceptionMessages() {}

    public static String causeOrSelfMessage(Throwable exception) {
        String message = exception.getCause() != null
                ? exception.getCause().getMessage()
                : exception.getMessage();
        return message != null ? message : "An unexpected error occurred";
    }
}
