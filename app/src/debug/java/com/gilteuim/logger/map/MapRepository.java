package com.gilteuim.logger.map;

import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.Presets;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.geofence.GeofenceManager;

import java.util.ArrayList;
import java.util.List;

final class MapRepository {
    record Snapshot(List<MapState.Place> places, RideCandidateEntity candidate, int pending, List<String> floors) {
        MapState.Place find(long id) {
            for (MapState.Place p : places) if (p.building.id == id) return p;
            return null;
        }
    }

    private final AppDatabase database;
    private final AppDao dao;

    MapRepository(AppDatabase database) {
        this.database = database;
        dao = database.dao();
    }

    void seed() {
        database.runInTransaction(() -> Presets.seed(dao));
    }

    Snapshot load(long candidateId, long selected) {
        List<MapState.Place> places = new ArrayList<>();
        for (BuildingEntity b : dao.buildings()) {
            places.add(new MapState.Place(b, dao.facilitiesForBuilding(b.id),
                    b.id == selected ? dao.recentMapRides(b.id) : new ArrayList<>()));
        }
        List<String> floors = new ArrayList<>();
        if (selected > 0) {
            for (FloorEntity floor : dao.floors(selected)) floors.add(floor.label);
        }
        return new Snapshot(places, candidateId > 0 ? dao.candidate(candidateId) : null,
                dao.countAllPendingCandidates(), floors);
    }

    long save(long id, String name, BuildingMap.Position position, Integer radius, boolean enabled) {
        if (MapState.blank(name) || !GeofenceManager.isValidCoordinates(position.lat(), position.lon())
                || (radius != null && (radius < 50 || radius > 500))) throw new IllegalArgumentException();
        return database.runInTransaction(() -> {
            BuildingEntity b = id > 0 ? dao.building(id) : new BuildingEntity();
            if (b == null) throw new IllegalStateException("Building removed");
            applyEdit(b, name, position, radius, enabled);
            if (id <= 0) {
                b.id = dao.insertBuilding(b);
                b.code = SplitRole.customCode(b.id);
            }
            dao.updateBuilding(b);
            return b.id;
        });
    }

    static void applyEdit(BuildingEntity b, String name, BuildingMap.Position position,
                          Integer radius, boolean enabled) {
        // Leave an implicit preset alone, but keep saved coordinates for re-enabling in Facilities.
        boolean useDefault = !enabled && b.latitude == null && b.longitude == null
                && b.code != null && position.equals(MapState.STATIONS.get(b.code));
        b.name = name.trim();
        b.latitude = useDefault ? null : position.lat();
        b.longitude = useDefault ? null : position.lon();
        b.geofenceEnabled = enabled;
        if (radius != null) b.geofenceRadiusM = radius;
    }
}
