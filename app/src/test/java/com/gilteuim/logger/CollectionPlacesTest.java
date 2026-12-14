package com.gilteuim.logger;

import static org.junit.Assert.*;

import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.CollectionPlaces;
import com.gilteuim.logger.data.ProgressRepo;
import com.gilteuim.logger.data.SessionEntity;

import org.junit.Test;

import java.util.List;

public class CollectionPlacesTest {
    private static BuildingEntity building(String code, String name) {
        BuildingEntity b = new BuildingEntity();
        b.id = 17;
        b.code = code;
        b.name = name;
        return b;
    }

    @Test public void cleanWhitespaceAndRejectBlankNames() {
        assertEquals("", CollectionPlaces.clean(null));
        assertEquals("", CollectionPlaces.clean(" \t\u3000\u00a0\u200b"));
        assertEquals("시내 걷기", CollectionPlaces.clean("  시내  \t 걷기  "));
    }

    @Test public void compareAgainstStoredAndCanonicalNames() {
        List<BuildingEntity> places = List.of(building("custom_17", "Cafe Park"));
        assertTrue(CollectionPlaces.taken("  ＣＡＦＥ   park ", places));
        assertFalse(CollectionPlaces.taken("카페", places));
        assertTrue(CollectionPlaces.taken("간 석역", places));
        for (RoutePlan.Station st : RoutePlan.STATIONS) {
            assertTrue(CollectionPlaces.taken(st.name, places));
        }
    }

    @Test public void externalAliasesRequireTheLockedCardForNewAndExistingNames() {
        for (String name : List.of("간석 1번출구", "Ganseok Station", "간석역 (외부 시험)", "Ganseok Station - platform 1",
                "B", "b_ganseok_stn", "gan-seok", "간_석", "간석북광장", "간석2번출구", "간석남부",
                "환승/간석·계단", "상가(간석)", "입구\u00a0간석\u00a0통로", "간 석 역 카페", "간석-주변")) {
            BuildingEntity existing = building("custom_17", name);
            assertTrue(CollectionPlaces.isCustom(existing));
            for (String input : List.of(existing.name, CollectionPlaces.clean(name))) {
                RoutePlan.Station target = CollectionPlaces.requiredStation(input);
                assertSame(name, RoutePlan.byCode("ganseok_stn"), target);
                assertEquals(SplitRole.TEST_EXTERNAL, target.splitRole);
            }
        }
    }

    @Test public void validationStationAliasesDoNotBecomeTrainingSessions() {
        for (String name : List.of("백운", "백운역", "백운역 2번 출구", "백운동광장", "Baegun Station",
                "baegun_stn", "baegun-station-exit-2")) {
            RoutePlan.Station target = CollectionPlaces.requiredStation(name);
            assertSame(name, RoutePlan.byCode("baegun_stn"), target);
            assertEquals(SplitRole.VAL, target.splitRole);
        }
    }

    @Test public void unrelatedNamesAndTrainingLocationsRemainAvailable() {
        for (String name : List.of("카페", "시내 걷기", "간석동 카페", "간석오거리역", "백운산", "백운역 근처 아파트",
                "Baegun Station Plaza Hotel", "B동", "부평 시장역", "동암 남광장", "Bupyeong Station")) {
            assertNull(name, CollectionPlaces.requiredStation(name));
        }
    }

    @Test public void onlyUserBuildingsCanBeOpenedByRowId() {
        assertFalse(CollectionPlaces.isCustom(null));
        for (String code : List.of("dev_home", "inha_60th", "inha_univ_stn", "custom_18", "ganseok_stn")) {
            assertFalse(CollectionPlaces.isCustom(building(code, "이름")));
        }
        assertTrue(CollectionPlaces.isCustom(building(null, "이전 사용자 장소")));
        assertTrue(CollectionPlaces.isCustom(building("custom_17", "고급에서 등록")));
    }

    @Test public void customSessionDoesNotCountTowardStationTargets() {
        SessionEntity session = new SessionEntity();
        session.buildingId = 17;
        session.buildingCode = SplitRole.customCode(17);
        assertEquals("train", SplitRole.defaultFor(session.buildingCode));
        assertNull(RoutePlan.byCode(session.buildingCode));
        assertEquals(List.of("bupyeong_stn", "dongam_stn", "baegun_stn", "ganseok_stn"), RoutePlan.stationCodes());
        for (RoutePlan.Station st : RoutePlan.STATIONS) {
            assertFalse(ProgressRepo.matchesBuilding(session, st.code, 17));
        }
        assertEquals(SplitRole.TEST_EXTERNAL, RoutePlan.byCode("ganseok_stn").splitRole);
    }
}
