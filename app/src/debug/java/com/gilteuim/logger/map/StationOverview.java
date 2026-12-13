package com.gilteuim.logger.map;

import java.util.List;

/** Fit the local Gyeongin corridor in the unobstructed map area, in density-independent pixels. */
record StationOverview(BuildingMap.Position center, double widthMeters, double heightMeters) {
    private static final double METERS_PER_DEGREE = 111319.49;

    static StationOverview from(List<MapState.Place> places) {
        double south = 90, north = -90, west = 180, east = -180;
        float radius = 0;
        int count = 0;
        for (MapState.Place place : places) {
            String code = place.building.code;
            if (code == null || !MapState.STATIONS.containsKey(code) || !place.located()) continue;
            BuildingMap.Position p = place.position();
            north = Math.max(north, p.lat());
            south = Math.min(south, p.lat());
            east = Math.max(east, p.lon());
            west = Math.min(west, p.lon());
            radius = Math.max(radius, MapState.radius(place.building.geofenceRadiusM));
            count++;
        }
        if (count < 2) return null;
        BuildingMap.Position center = new BuildingMap.Position((south + north) / 2, (west + east) / 2);
        double cos = Math.cos(Math.toRadians(center.lat()));
        return new StationOverview(center, (east - west) * METERS_PER_DEGREE * cos + 2 * radius,
                (north - south) * METERS_PER_DEGREE + 2 * radius);
    }

    double zoom(float widthDp, float heightDp) {
        // Reserve space around the circles for marker badges and map attribution.
        double pixelsPerMeter = Math.min(Math.max(48, widthDp - 100) / widthMeters,
                Math.max(48, heightDp - 144) / heightMeters);
        double scale = 156543.03392 * Math.cos(Math.toRadians(center.lat())) * pixelsPerMeter;
        return Math.max(3, Math.min(19, Math.log(scale) / Math.log(2)));
    }
}
