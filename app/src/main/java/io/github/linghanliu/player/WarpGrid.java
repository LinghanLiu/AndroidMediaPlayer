package io.github.linghanliu.player;

import java.util.Arrays;

/** Mutable output-space mesh. Position, texture UV and brightness stay independent. */
final class WarpGrid {
    static final int MIN_CELLS = 2;
    static final int MAX_CELLS = 32;

    static final class Point {
        float x, y, u, v, brightness;
        Point(float x, float y, float u, float v, float brightness) {
            this.x = x; this.y = y; this.u = u; this.v = v; this.brightness = brightness;
        }
        Point copy() { return new Point(x, y, u, v, brightness); }
    }

    final int width, height, columns, rows;
    final Point[] points;

    WarpGrid(int width, int height, int columns, int rows) {
        if (width < 1 || height < 1) throw new IllegalArgumentException("Invalid display size");
        if (columns < MIN_CELLS || columns > MAX_CELLS || rows < MIN_CELLS || rows > MAX_CELLS)
            throw new IllegalArgumentException("Grid subdivisions out of range");
        this.width = width; this.height = height; this.columns = columns; this.rows = rows;
        points = new Point[(columns + 1) * (rows + 1)];
        for (int y = 0; y <= rows; y++) for (int x = 0; x <= columns; x++) {
            float u = x / (float) columns, v = y / (float) rows;
            points[index(x, y)] = new Point(u * width, v * height, u, v, 1f);
        }
    }

    int index(int x, int y) { return y * (columns + 1) + x; }

    WarpGrid copy() {
        WarpGrid g = new WarpGrid(width, height, columns, rows);
        for (int i = 0; i < points.length; i++) g.points[i] = points[i].copy();
        return g;
    }

    void reset() {
        for (int y = 0; y <= rows; y++) for (int x = 0; x <= columns; x++) {
            float u = x / (float) columns, v = y / (float) rows;
            points[index(x, y)] = new Point(u * width, v * height, u, v, 1f);
        }
    }

    void preset(int preset) {
        reset();
        for (int y = 0; y <= rows; y++) for (int x = 0; x <= columns; x++) {
            float u = x / (float) columns, v = y / (float) rows;
            Point p = points[index(x, y)];
            float nx = u - .5f, ny = v - .5f;
            switch (preset) {
                case 1: // pronounced trapezoid, narrow top edge
                    float half = .29f + .17f * v;
                    p.x = (.5f + nx * (half / .5f)) * width;
                    p.y = v * height;
                    break;
                case 2: // barrel: radial center bulge
                    float barrel = .48f * (1f - 2f * (nx * nx + ny * ny));
                    p.x = (.5f + nx * (1f + barrel)) * width;
                    p.y = (.5f + ny * (1f + barrel)) * height;
                    break;
                case 3: // pincushion: radial center contraction
                    float pillow = -.48f * (1f - 2f * (nx * nx + ny * ny));
                    p.x = (.5f + nx * (1f + pillow)) * width;
                    p.y = (.5f + ny * (1f + pillow)) * height;
                    break;
                case 4: // visible 2D wave
                    p.x = (u + .10f * (float)Math.sin(v * Math.PI * 2.0)) * width;
                    p.y = (v + .10f * (float)Math.sin(u * Math.PI * 2.0)) * height;
                    break;
                default: // free starts as a regular grid
                    break;
            }
        }
    }

    boolean valid() {
        if (points.length != (columns + 1) * (rows + 1)) return false;
        for (Point p : points) {
            if (p == null || !finite(p.x) || !finite(p.y) || !finite(p.u) || !finite(p.v)
                    || !finite(p.brightness) || p.u < 0f || p.u > 1f || p.v < 0f || p.v > 1f
                    || p.brightness < 0f || p.brightness > 2f) return false;
        }
        return true;
    }

    private static boolean finite(float v) { return !Float.isNaN(v) && !Float.isInfinite(v); }
}
