package com.gilteuim.logger.visit;

import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.geofence.GeofenceManager;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    @Test public void explicitStopClearsAllOverlapsEvenIfAlreadyDraining() {
        Map<Long, Integer> waiting = new LinkedHashMap<>();
        waiting.put(2L, 102);
        waiting.put(3L, 103);
        assertNull(DetectApp.nextWaiting(waiting, true, false, (b, id) -> true));
        assertTrue(waiting.isEmpty());
        assertNull(DetectApp.nextWaiting(waiting, false, false, (b, id) -> true));
    }

    @Test public void naturalExitStillHandsOffToFirstCurrentVisit() {
        Map<Long, Integer> waiting = new LinkedHashMap<>();
        waiting.put(2L, 102);
        waiting.put(3L, 103);
        waiting.put(4L, 104);
        assertEquals(Map.entry(3L, 103), DetectApp.nextWaiting(waiting, false, false, (b, id) -> id != 102));
        assertEquals(Map.of(4L, 104), waiting);
    }

    @Test public void retireOnlyUnmonitoredOrPreviousBootVisits() {
        VisitStore.OpenVisit a = new VisitStore.OpenVisit(1L, 101, 7);
        VisitStore.OpenVisit b = new VisitStore.OpenVisit(2L, 102, 7);
        assertTrue(a.shouldRetire(7, Set.of(2L)));
        assertFalse(b.shouldRetire(7, Set.of(2L)));
        assertTrue(b.shouldRetire(7, Set.of()));
        assertTrue(a.shouldRetire(8, Set.of(1L)));
        assertTrue(VisitStore.accept(7, 900, true, 8, 1, true));
    }

    @Test public void staleReviewCannotDismissAnUnseenRideEvenWhenOnlyOneRemains() {
        RideCandidateEntity deferred = ride("elevator"), added = ride("escalator");
        deferred.id = 10;
        added.id = 11;
        assertFalse(VisitReview.canDismiss(Set.of(10L), List.of(added)));
        assertFalse(VisitReview.canDismiss(Set.of(10L), List.of(deferred, added)));
        assertTrue(VisitReview.canDismiss(Set.of(10L, 11L), List.of(deferred)));
        assertTrue(VisitReview.canDismiss(Set.of(10L), List.of()));
    }

    @Test public void changingCenterOrRadiusRetiresOnlyThatRegion() {
        String registered = "1|2:0.000000,0.000000,200.0|12:1.000000,1.000000,200.0";
        BuildingEntity a = new BuildingEntity(), b = new BuildingEntity();
        a.id = 2;
        a.latitude = a.longitude = 0.0;
        b.id = 12;
        b.latitude = b.longitude = 1.0;
        a.geofenceRadiusM = 50;
        assertTrue(GeofenceManager.regionReplaced(registered, a));
        assertFalse(GeofenceManager.regionReplaced(registered, b));
        a.geofenceRadiusM = 200;
        a.latitude = 0.001;
        assertTrue(GeofenceManager.regionReplaced(registered, a));
        a.latitude = 0.0;
        a.longitude = 0.001;
        assertTrue(GeofenceManager.regionReplaced(registered, a));
        a.longitude = 0.0;
        a.name = "renamed";
        assertFalse(GeofenceManager.regionReplaced(registered, a));
    }

    @Test public void sameEffectiveRadiusAndUnrelatedRegistrationsDoNotSplitAVisit() {
        BuildingEntity a = new BuildingEntity();
        a.id = 2;
        a.latitude = a.longitude = 0.0;
        a.geofenceRadiusM = 40;
        assertFalse(GeofenceManager.regionReplaced("1|2:0.000000,0.000000,50.0", a));
        assertFalse(GeofenceManager.regionReplaced("1|12:0.000000,0.000000,200.0", a));
        assertFalse(GeofenceManager.regionReplaced("", a));
        a.geofenceRadiusM = 0;
        assertFalse(GeofenceManager.regionReplaced("1|2:0.000000,0.000000,200.0", a));
    }
}
