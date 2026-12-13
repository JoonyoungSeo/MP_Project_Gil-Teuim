package com.gilteuim.logger.map;

import static com.gilteuim.logger.map.MapState.Status.*;
import static org.junit.Assert.*;

import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FacilityEntity;
import com.gilteuim.logger.data.RideCandidateEntity;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MapStateTest {
    private final BuildingEntity building = new BuildingEntity();
    private final MapState.Place place = new MapState.Place(building, List.of(), List.of());

    public MapStateTest() {
        building.id = 3;
        building.name = "인하대역 A";
        building.latitude = 37.45;
        building.longitude = 126.65;
        building.geofenceEnabled = true;
    }

    @Test public void manualDetectionWinsEvenWithoutBackgroundPermission() {
        building.geofenceEnabled = false;
        assertEquals(ACTIVE, place.status(3, false));
        assertEquals(OFF, place.status(4, true));
    }

    @Test public void bannerReflectsRunningServiceIndependentlyOfSubsequentPermissionChanges() {
        assertEquals(MapState.Banner.VISIBLE_ONLY, MapState.banner(true, false, false));
        assertEquals(MapState.Banner.VISIBLE_AND_WATCHING, MapState.banner(true, false, true));
        assertEquals(MapState.Banner.ON, MapState.banner(true, true, false));
        assertEquals(MapState.Banner.ON, MapState.banner(false, false, true));
        assertEquals(MapState.Banner.OFF, MapState.banner(false, false, false));
    }

    @Test public void waitingRequiresRegistrationAndValidCoordinates() {
        assertEquals(WAITING, place.status(-1, true));
        assertEquals(OFF, place.status(-1, false));
        building.latitude = null;
        assertFalse(place.located());
        assertEquals(OFF, place.status(-1, true));
        building.latitude = Double.NaN;
        assertFalse(place.located());
        building.latitude = 90.0;
        building.longitude = -180.0;
        assertTrue(place.located());
        building.longitude = 181.0;
        assertFalse(place.located());
    }

    @Test public void retiredPresetsRemainAddressableButOnlyActiveOnesAreListed() {
        MapRepository.Snapshot data = new MapRepository.Snapshot(List.of(place), null, 0, List.of());
        for (String code : List.of("inha_60th", "inha_univ_stn")) {
            building.code = code;
            assertFalse(place.browsable(-1));
            assertFalse(place.browsable(4));
            assertTrue(place.browsable(3));
            assertSame(place, data.find(3));
        }
        building.code = "ganseok_stn";
        assertTrue(place.browsable(-1));
        building.code = "custom_3";
        assertTrue(place.browsable(-1));
    }

    @Test public void stationFallbackIsDisplayOnlyAndCannotEnableMonitoring() {
        building.latitude = building.longitude = null;
        for (String station : List.of("bupyeong_stn", "dongam_stn", "baegun_stn", "ganseok_stn")) {
            building.code = station;
            assertTrue(place.approximate());
            assertTrue(place.position().lat() > 37.46 && place.position().lat() < 37.50);
            assertTrue(place.position().lon() > 126.69 && place.position().lon() < 126.73);
            assertEquals(200, MapState.radius(building.geofenceRadiusM), 0);
            assertEquals(OFF, place.status(-1, true));
            assertNull(building.latitude);
        }
        building.code = "custom_3";
        assertFalse(place.located());
    }

    @Test public void radiusOnlySaveKeepsPresetImplicitAndCreditedWhenFiltered() {
        for (String code : MapState.STATIONS.keySet()) {
            BuildingEntity station = new BuildingEntity();
            station.code = code;
            MapState.Place pin = new MapState.Place(station, List.of(), List.of());
            BuildingMap.Position preset = pin.position();
            MapRepository.applyEdit(station, "역", new BuildingMap.Position(preset.lat(), preset.lon()), 310, false);
            assertNull(station.latitude);
            assertNull(station.longitude);
            assertEquals(310, station.geofenceRadiusM, 0);
            MapState.Place saved = new MapState.Place(station, List.of(), List.of());
            assertTrue(saved.matches("역", OFF, saved.status(-1, true)));
            assertEquals(preset, saved.position());
            assertTrue(saved.approximate());
        }
    }

    @Test public void persistedPresetKeepsCreditEvenWhenUsedForMonitoring() {
        building.code = "dongam_stn";
        BuildingMap.Position preset = MapState.STATIONS.get(building.code);
        building.latitude = preset.lat();
        building.longitude = preset.lon();
        building.geofenceEnabled = false;
        assertTrue(place.approximate()); // Rows saved by the previous editor.
        MapRepository.applyEdit(building, building.name, place.position(), 280, false);
        assertEquals(preset.lat(), building.latitude, 0);
        assertEquals(preset.lon(), building.longitude, 0);
        MapRepository.applyEdit(building, building.name, place.position(), null, true);
        assertEquals(WAITING, place.status(-1, true));
        assertTrue(place.approximate());
        MapRepository.applyEdit(building, building.name, place.position(), 320, true);
        assertEquals(preset, place.position());
        assertTrue(place.approximate());
        assertEquals(WAITING, place.status(-1, true));
    }

    @Test public void disablingMonitoringKeepsCoordinatesAvailableToFacilities() {
        building.code = "bupyeong_stn";
        building.latitude = building.longitude = null;
        BuildingMap.Position preset = place.position();
        MapRepository.applyEdit(building, building.name, preset, null, true);
        assertEquals(WAITING, place.status(-1, true));
        MapRepository.applyEdit(building, building.name, place.position(), null, false);
        assertEquals(OFF, place.status(-1, true));
        assertEquals(preset.lat(), building.latitude, 0);
        assertEquals(preset.lon(), building.longitude, 0);
        assertTrue(place.approximate());
    }

    @Test public void facilitiesSixDecimalRoundTripKeepsStationCredit() {
        for (String code : MapState.STATIONS.keySet()) {
            building.code = code;
            BuildingMap.Position preset = MapState.STATIONS.get(code);
            building.latitude = Double.parseDouble(String.format(Locale.US, "%.6f", preset.lat()));
            building.longitude = Double.parseDouble(String.format(Locale.US, "%.6f", preset.lon()));
            assertTrue(place.approximate());
            assertEquals(WAITING, place.status(-1, true));
            building.longitude += 0.0000001;
            assertFalse(place.approximate());
        }
    }

    @Test public void movingStationPersistsNewPositionAndClearsPresetCredit() {
        building.code = "ganseok_stn";
        building.latitude = building.longitude = null;
        BuildingMap.Position preset = place.position();
        BuildingMap.Position moved = new BuildingMap.Position(preset.lat(), preset.lon() + 0.00001);
        MapRepository.applyEdit(building, building.name, moved, null, false);
        assertEquals(moved, place.position());
        assertFalse(place.approximate());
        MapRepository.applyEdit(building, building.name, place.position(), 250, false);
        assertEquals(moved, place.position());
        assertFalse(place.approximate());
    }

    @Test public void overviewFramesAllStationCirclesAndIgnoresUnrelatedBuildings() {
        List<MapState.Place> stations = new ArrayList<>();
        for (String code : MapState.STATIONS.keySet()) {
            BuildingEntity station = new BuildingEntity();
            station.code = code;
            stations.add(new MapState.Place(station, List.of(), List.of()));
        }
        building.latitude = 0.0;
        stations.add(place);
        StationOverview overview = StationOverview.from(stations);
        assertNotNull(overview);
        assertEquals(37.477183, overview.center().lat(), 0.000001);
        assertEquals(126.7083836, overview.center().lon(), 0.000001);
        double cos = Math.cos(Math.toRadians(overview.center().lat()));
        double scale = Math.pow(2, overview.zoom(384, 520)) / (156543.03392 * cos);
        for (BuildingMap.Position p : MapState.STATIONS.values()) {
            assertTrue((Math.abs(p.lon() - overview.center().lon()) * 111320 * cos + 200) * scale < 143);
            assertTrue((Math.abs(p.lat() - overview.center().lat()) * 111320 + 200) * scale < 189);
        }
        assertNull(StationOverview.from(List.of(place)));
        stations.get(0).building.geofenceRadiusM = 500;
        assertTrue(StationOverview.from(stations).zoom(384, 520) < overview.zoom(384, 520));
    }

    @Test public void adjustedStationCoordinatesWinOverApproximateDefaults() {
        building.code = "bupyeong_stn";
        assertFalse(place.approximate());
        assertEquals(new BuildingMap.Position(37.45, 126.65), place.position());
        assertEquals(WAITING, place.status(-1, true));
        building.longitude = null;
        assertFalse(place.located());
    }

    @Test public void searchAndStatusFilterAreCombined() {
        assertTrue(place.matches(" 역 a ", WAITING, WAITING));
        assertTrue(place.matches("인하", null, ACTIVE));
        assertFalse(place.matches("역", OFF, WAITING));
        assertFalse(place.matches("간석", null, WAITING));
    }

    @Test public void onlyTheEditorCapsExistingRadii() {
        assertEquals(200, MapState.sliderRadius(Float.NaN));
        assertEquals(200, MapState.sliderRadius(0));
        assertEquals(50, MapState.sliderRadius(3));
        assertEquals(50, MapState.sliderRadius(50));
        assertEquals(500, MapState.sliderRadius(500));
        assertEquals(500, MapState.sliderRadius(640));
        assertEquals(640, MapState.radius(640), 0);
    }

    @Test public void legacyRadiusSurvivesUntilSliderMoves() {
        assertEquals(640, MapState.previewRadius(640, false, 500), 0);
        assertEquals(205.5, MapState.previewRadius(205.5f, false, 206), 0);
        assertEquals(310, MapState.previewRadius(640, true, 310), 0);
        assertEquals(500, MapState.previewRadius(640, true, 500), 0);
    }

    @Test public void manualStartKeepsKnownFloorAndAllowsSensorOnly() {
        MapState.ManualStart precise = MapState.ManualStart.from("  B2 ", true);
        assertEquals("B2", precise.floor());
        assertTrue(precise.foreground());
        MapState.ManualStart reduced = MapState.ManualStart.from(" 1 ", false);
        assertEquals("1", reduced.floor());
        assertFalse(reduced.foreground());
        assertEquals("", MapState.ManualStart.from("  ", false).floor());
    }

    @Test public void countsFacilitiesNotRepeatedTripsOrPendingCandidates() {
        FacilityEntity lift = facility(7, "elevator", "B1");
        lift.confirmCount = 12;
        MapState.Place p = new MapState.Place(building, List.of(lift, facility(8, "escalator", "B1"),
                facility(9, "elevator", "2")), List.of(new RideCandidateEntity()));
        assertEquals(2, p.counts.elevators);
        assertEquals(1, p.counts.escalators);
        assertEquals(2, p.groups.size());
        assertEquals(1, p.groups.get("B1 · 서쪽").escalators);
        assertEquals(1, p.groups.get("B1 · 서쪽").elevators);
        assertEquals(0, p.groups.get("2 · 서쪽").escalators);
    }

    @Test public void notificationCannotHighlightAnUnrelatedFacility() {
        FacilityEntity f = facility(7, "elevator", "1");
        MapState.Place p = new MapState.Place(building, List.of(f), List.of());
        RideCandidateEntity ride = new RideCandidateEntity();
        ride.buildingId = building.id;
        assertNull(p.match(ride));
        ride.matchedFacilityId = 7;
        assertSame(f, p.match(ride));
        ride.buildingId++;
        assertNull(p.match(ride));
        ride.buildingId--;
        f.buildingId++;
        assertNull(p.match(ride));
    }

    private FacilityEntity facility(long id, String kind, String floor) {
        FacilityEntity f = new FacilityEntity();
        f.id = id;
        f.kind = kind;
        f.buildingId = building.id;
        f.floorLabel = floor;
        f.lobbyName = "서쪽";
        return f;
    }
}
