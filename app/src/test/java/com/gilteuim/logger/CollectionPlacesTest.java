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
