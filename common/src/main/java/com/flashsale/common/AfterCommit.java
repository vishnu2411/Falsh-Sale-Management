package com.flashsale.common;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * For things that should happen only if the current transaction is saved, such as counting it or logging it. They can
 * be lost in a crash, so anything that must happen belongs in the outbox instead.
 */
public final class AfterCommit {

    private AfterCommit() {
    }

    public static void run(Runnable action) {
        // The request or event may have finished its work by then, so remember which one this was.
        var correlationId = CorrelationId.current();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try (var ignored = CorrelationId.use(correlationId)) {
                    action.run();
                }
            }
        });
    }
}
