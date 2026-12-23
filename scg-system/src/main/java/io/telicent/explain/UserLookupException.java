package io.telicent.explain;

/**
 * Thrown when a user's attributes can't be found out. The message is returned to the administrator who asked.
 */
public class UserLookupException extends Exception {

    /**
     * Creates a new exception
     *
     * @param message Message
     */
    public UserLookupException(String message) {
        super(message);
    }

    /**
     * Creates a new exception
     *
     * @param message Message
     * @param cause   Cause
     */
    public UserLookupException(String message, Throwable cause) {
        super(message, cause);
    }
}
