package com.gilteuim.logger.visit;

import com.gilteuim.logger.data.RideCandidateEntity;

import java.io.Serializable;

/** One explicitly chosen answer. Absence of a draft is distinct from choosing later. */
record ReviewDraft(String choice, String from, String to, String lobby, String name) implements Serializable {
    static final String LIFT = "elevator", ESCALATOR = "escalator", NO = "no", LATER = "later";

    static ReviewDraft of(String choice) {
        return new ReviewDraft(choice, null, null, null, null);
    }

    boolean confirms() {
        return LIFT.equals(choice) || ESCALATOR.equals(choice);
    }

    boolean edited() {
        return confirms() && from != null;
    }

    ReviewDraft change(String value) {
        return new ReviewDraft(value, from, to, lobby, name);
    }

    boolean appliesTo(RideCandidateEntity row, int visit) {
        return (confirms() || NO.equals(choice)) && row != null
                && row.notificationId == visit && "pending".equals(row.status);
    }
}
