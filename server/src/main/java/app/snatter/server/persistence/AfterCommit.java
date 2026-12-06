package app.snatter.server.persistence;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@ApplicationScoped
public class AfterCommit {

    private final TransactionSynchronizationRegistry transactions;

    public AfterCommit(TransactionSynchronizationRegistry transactions) {
        this.transactions = transactions;
    }

    /** Runs once the current transaction commits; immediately if there is none. */
    public void run(Runnable action) {
        afterCompletion(Status.STATUS_COMMITTED, action);
    }

    /** Runs if the current transaction rolls back; never if there is none. */
    public void onRollback(Runnable action) {
        afterCompletion(Status.STATUS_ROLLEDBACK, action);
    }

    /**
     * Gives {@code sink} the last value offered under {@code key} in the current
     * transaction, once it commits: one call however many values were offered,
     * and none on rollback. With no transaction, gives it the value at once.
     */
    public <T> void runWithLast(Object key, T value, Consumer<? super T> sink) {
        if (transactions.getTransactionStatus() == Status.STATUS_NO_TRANSACTION) {
            sink.accept(value);
            return;
        }
        @SuppressWarnings("unchecked")
        AtomicReference<T> last = (AtomicReference<T>) transactions.getResource(key);
        if (last != null) {
            last.set(value);
            return;
        }
        AtomicReference<T> first = new AtomicReference<>(value);
        transactions.putResource(key, first);
        run(() -> sink.accept(first.get()));
    }

    private void afterCompletion(int whenStatus, Runnable action) {
        if (transactions.getTransactionStatus() == Status.STATUS_NO_TRANSACTION) {
            if (whenStatus == Status.STATUS_COMMITTED) {
                action.run();
            }
            return;
        }
        transactions.registerInterposedSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                if (status == whenStatus) {
                    action.run();
                }
            }
        });
    }
}
