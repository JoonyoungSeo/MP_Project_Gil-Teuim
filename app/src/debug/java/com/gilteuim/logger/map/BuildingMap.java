package com.gilteuim.logger.map;

import java.util.List;

/** Geographic coordinates in degrees and ground distances in metres, independent of tile SDK. */
interface BuildingMap {
    record Position(double lat, double lon) {}
    record Pin(long id, Position center, float radius, int color, String name, String badge) {}

    interface Listener {
        void onSelect(long id);
        void onLongPress(Position position);
        void onBackgroundTap();
    }

    void render(List<Pin> pins, long selected);
    void focus(Position position, double zoom, int offsetY);
    Position at(int y);
    double zoom();
    void locate(Position position);
    void resume();
    void pause();
    void destroy();
}
