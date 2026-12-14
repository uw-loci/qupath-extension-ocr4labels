package qupath.ext.ocr4labels.ui;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Tells whether the result of background work still belongs to what a dialog shows.
 * Take a token when the work starts, advance when the shown item changes, and apply
 * a result only while its token is current.
 */
final class ResultGeneration {

    private final AtomicLong generation = new AtomicLong();

    /**
     * Marks every token handed out so far as stale.
     *
     * @return the new current token
     */
    long advance() {
        return generation.incrementAndGet();
    }

    /**
     * @return the token for work started now
     */
    long current() {
        return generation.get();
    }

    /**
     * @param token a token from {@link #current()}
     * @return true if the shown item has not changed since the token was taken
     */
    boolean isCurrent(long token) {
        return generation.get() == token;
    }

    /**
     * Wraps a result handler so that it does nothing once its token is stale.
     *
     * @param <T> the result type
     * @param token a token from {@link #current()}
     * @param apply the handler to run for a current result
     * @return the guarded handler
     */
    <T> Consumer<T> onlyIfCurrent(long token, Consumer<T> apply) {
        return result -> {
            if (isCurrent(token)) {
                apply.accept(result);
            }
        };
    }
}
