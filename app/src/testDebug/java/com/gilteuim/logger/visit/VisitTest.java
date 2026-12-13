package com.gilteuim.logger.visit;

import com.gilteuim.logger.data.RideCandidateEntity;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class VisitTest {
    private RideCandidateEntity ride(String kind) {
        RideCandidateEntity ride = new RideCandidateEntity();
        ride.buildingName = "간석역";
        ride.predictedKind = kind;
        return ride;
    }

    @Test public void oneRideUsesActualStationAndMode() {
        assertEquals("간석역에서 엘리베이터 타셨나요?", VisitNotice.question(List.of(ride("elevator"))));
        assertEquals("간석역에서 에스컬레이터 타셨나요?", VisitNotice.question(List.of(ride("escalator"))));
        RideCandidateEntity custom = ride("elevator");
        custom.buildingName = "도서관";
        assertEquals("도서관에서 엘리베이터 타셨나요?", VisitNotice.question(List.of(custom)));
    }

    @Test public void summaryCountsOnlyTheModesUsed() {
        RideCandidateEntity e = ride("elevator"), s = ride("escalator");
        assertEquals("간석역에서 이렇게 타셨나요?", VisitNotice.question(List.of(e, s, s)));
        assertEquals("엘리베이터 1번, 에스컬레이터 2번", VisitNotice.summary(List.of(s, e, s)));
        assertEquals("에스컬레이터 2번", VisitNotice.summary(List.of(s, s)));
        assertEquals("엘리베이터 2번", VisitNotice.summary(List.of(e, e)));
    }

    @Test public void oldExitCannotCloseNextVisitOrLateEntryReviveClosedVisit() {
        assertFalse(VisitStore.accept(3, 300, true, 3, 299, false));
        assertFalse(VisitStore.accept(3, 300, false, 3, 299, true));
        assertTrue(VisitStore.accept(3, 300, false, 3, 301, true));
        assertTrue(VisitStore.accept(3, 300, true, 3, 301, false));
    }

    @Test public void duplicatesAndEqualTimestampsFavorExit() {
        assertFalse(VisitStore.accept(1, 99, true, 1, 99, true));
        assertTrue(VisitStore.accept(1, 99, true, 1, 99, false));
        assertFalse(VisitStore.accept(1, 99, false, 1, 99, true));
        assertFalse(VisitStore.accept(1, 99, false, 1, 99, false));
    }

    @Test public void elapsedTimeCanRestartAtBoot() {
        assertTrue(VisitStore.accept(3, 9999, true, 4, 4, false));
    }
}
