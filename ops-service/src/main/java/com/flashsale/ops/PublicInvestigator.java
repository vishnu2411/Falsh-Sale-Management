package com.flashsale.ops;

import com.flashsale.common.ApiException;
import com.flashsale.common.BusyException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Investigations for people without the operations token. One report takes about 30 queries, and monitoring shares its
 * server with the sale, so only a few run at once however many people ask.
 */
@Component
class PublicInvestigator {

    private static final Logger log = LoggerFactory.getLogger(PublicInvestigator.class);
    private static final int AT_ONCE = 2;
    private static final Duration PATIENCE = Duration.ofSeconds(3);

    private final Semaphore places = new Semaphore(AT_ONCE);
    private final Investigator investigator;
    private final Question question;

    PublicInvestigator(Investigator investigator, Question question) {
        this.investigator = investigator;
        this.question = question;
    }

    PublicReport answer(String text) {
        var period = periodOf(text);
        if (!enter()) {
            throw BusyException.overloaded();
        }
        try {
            return PublicReport.of(investigator.investigate(period));
        } catch (IllegalStateException e) {
            log.warn("No report: {}", e.getMessage());
            throw ApiException.unavailable("Monitoring");
        } finally {
            places.release();
        }
    }

    private Period periodOf(String text) {
        try {
            return question.period(text);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage());
        }
    }

    private boolean enter() {
        try {
            return places.tryAcquire(PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
