package com.gilteuim.logger.map;

import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FacilityEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.geofence.GeofenceManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** UI-only projection. Never mutate Room entities while previewing a radius. */
final class MapState {
    enum Status { ACTIVE, WAITING, OFF }

    enum Banner { ON, OFF, VISIBLE_ONLY, VISIBLE_AND_WATCHING }

    static Banner banner(boolean detecting, boolean foregroundStarted, boolean registered) {
        if (detecting && !foregroundStarted) return registered ? Banner.VISIBLE_AND_WATCHING : Banner.VISIBLE_ONLY;
        return detecting || registered ? Banner.ON : Banner.OFF;
    }

    static final class Counts {
        int elevators;
        int escalators;

        void add(FacilityEntity f) {
            if ("elevator".equals(f.kind)) elevators++;
            if ("escalator".equals(f.kind)) escalators++;
        }
    }

    // Approximate station buildings from OpenStreetMap contributors, via Nominatim.
    // Registration still requires an explicit save with automatic detection enabled.
    static final Map<String, BuildingMap.Position> STATIONS = Map.of(
            "bupyeong_stn", new BuildingMap.Position(37.4895879, 126.7233791),
            "dongam_stn", new BuildingMap.Position(37.4711034, 126.7028727),
            "baegun_stn", new BuildingMap.Position(37.4834750, 126.7075117),
            "ganseok_stn", new BuildingMap.Position(37.4647781, 126.6933881));

    // BuildingDialog writes both fields back at six decimals even for a floor-only edit.
    private static final Set<BuildingMap.Position> DIALOG_STATIONS = STATIONS.values().stream()
            .map(p -> new BuildingMap.Position(dialogCoordinate(p.lat()), dialogCoordinate(p.lon())))
            .collect(Collectors.toSet());

    private static double dialogCoordinate(double value) {
        return Double.parseDouble(String.format(Locale.US, "%.6f", value));
    }

    static boolean isStationPosition(BuildingMap.Position position) {
        return position != null && (STATIONS.containsValue(position) || DIALOG_STATIONS.contains(position));
    }

    static final class Place {
        final BuildingEntity building;
        final Counts counts = new Counts();
        final Map<String, Counts> groups = new LinkedHashMap<>();
        final List<FacilityEntity> facilities;
        final List<RideCandidateEntity> rides;

        Place(BuildingEntity b, List<FacilityEntity> facilities, List<RideCandidateEntity> rides) {
            building = b;
            this.facilities = facilities;
            this.rides = rides;
            for (FacilityEntity f : facilities) {
                counts.add(f);
                String group = location(f);
                groups.computeIfAbsent(group, key -> new Counts()).add(f);
            }
        }

        BuildingMap.Position position() {
            if (GeofenceManager.isValidCoordinates(building.latitude, building.longitude)) {
                return new BuildingMap.Position(building.latitude, building.longitude);
            }
            return building.latitude == null && building.longitude == null && building.code != null
                    ? STATIONS.get(building.code) : null;
        }

        boolean approximate() {
            return isStationPosition(position());
        }

        boolean located() { return position() != null; }

        boolean monitored(boolean registered) {
            return registered && building.geofenceEnabled
                    && GeofenceManager.isValidCoordinates(building.latitude, building.longitude);
        }

        Status status(long activeId, boolean registered) {
            if (building.id == activeId && activeId > 0) return Status.ACTIVE;
            return monitored(registered) ? Status.WAITING : Status.OFF;
        }

        boolean browsable(long activeId) {
            return (activeId > 0 && activeId == building.id) || !RoutePlan.isHidden(building.code);
        }

        boolean matches(String query, Status filter, Status status) {
            return (filter == null || filter == status)
                    && building.name.toLowerCase(Locale.ROOT).contains(query.trim().toLowerCase(Locale.ROOT));
        }

        FacilityEntity match(RideCandidateEntity ride) {
            if (ride == null || ride.buildingId != building.id || ride.matchedFacilityId <= 0) return null;
            for (FacilityEntity f : facilities) {
                if (f.id == ride.matchedFacilityId && f.buildingId == building.id) return f;
            }
            return null;
        }
    }

    static String location(FacilityEntity f) {
        return (blank(f.floorLabel) ? "층 미지정" : f.floorLabel)
                + " · " + (blank(f.lobbyName) ? "로비 미지정" : f.lobbyName);
    }

    static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }

    static float radius(float meters) {
        return !Float.isFinite(meters) || meters <= 0 ? GeofenceManager.DEFAULT_RADIUS_M : Math.max(50, meters);
    }

    // The legacy dialog also allows fractional radii and values above the slider maximum.
    static float previewRadius(float original, boolean moved, float slider) {
        return moved ? sliderRadius(slider) : radius(original);
    }

    record ManualStart(String floor, boolean foreground) {
        static ManualStart from(String floor, boolean fineLocation) {
            return new ManualStart(blank(floor) ? "" : floor.trim(), fineLocation);
        }
    }

    static int sliderRadius(float meters) {
        return Math.min(500, Math.round(radius(meters)));
    }
}
