package com.gilteuim.logger.visit;

import com.gilteuim.logger.data.RideCandidateEntity;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ReviewDraftTest {
    private static final int VISIT = 100001;

    private RideCandidateEntity pending() {
        RideCandidateEntity r = new RideCandidateEntity();
        r.notificationId = VISIT;
        r.status = "pending";
        return r;
    }

    @Test public void uncertainEmptyAndUnknownValuesDoNotCreateResponses() {
        for (String value : new String[]{null, "", ReviewDraft.LATER, "unknown"}) {
            assertFalse(ReviewDraft.of(value).confirms());
            assertFalse(ReviewDraft.of(value).appliesTo(pending(), VISIT));
        }
    }

    @Test public void onlyPendingInSameVisitCanChange() {
        RideCandidateEntity r = pending();
        for (String value : new String[]{ReviewDraft.LIFT, ReviewDraft.ESCALATOR, ReviewDraft.NO}) {
            ReviewDraft draft = ReviewDraft.of(value);
            r.status = "pending";
            assertTrue(draft.appliesTo(r, VISIT));
            assertFalse(draft.appliesTo(r, VISIT + 1));
            r.status = "confirmed";
            assertFalse(draft.appliesTo(r, VISIT));
            r.status = "rejected";
            assertFalse(draft.appliesTo(r, VISIT));
        }
    }

    @Test public void onlyOneAnswerPerRideAndNoImplicitAnswerForOthers() {
        Map<Long, ReviewDraft> answers = new LinkedHashMap<>();
        answers.put(20L, ReviewDraft.of(ReviewDraft.LIFT));
        answers.put(20L, ReviewDraft.of(ReviewDraft.NO));
        answers.put(21L, ReviewDraft.of(ReviewDraft.LATER));
        assertEquals(2, answers.size());
        assertFalse(answers.get(20L).confirms());
        assertTrue(answers.get(20L).appliesTo(pending(), VISIT));
        assertFalse(answers.get(21L).appliesTo(pending(), VISIT));
        assertNull(answers.get(22L));
    }

    @Test public void draftSurvivesSavedStateRoundTrip() throws Exception {
        ReviewDraft draft = new ReviewDraft(ReviewDraft.LIFT, "B1", "2", "동쪽", "1호기");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream os = new ObjectOutputStream(bytes)) { os.writeObject(draft); }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(draft, in.readObject());
        }
        assertTrue(draft.change(ReviewDraft.ESCALATOR).edited());
        assertFalse(draft.change(ReviewDraft.LATER).edited());
        assertEquals("B1", draft.change(ReviewDraft.ESCALATOR).from());
    }
}
