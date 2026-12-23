package io.github.linghanliu.player;

import android.content.Context;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.io.FileInputStream;
import java.io.FileOutputStream;

final class FusionConfigStore {
    private static final int VERSION = 1;
    private final File file;

    FusionConfigStore(Context context, Display display, int width, int height) {
        file = new File(new File(context.getFilesDir(), "fusion"),
                "display-" + display.getDisplayId() + "-" + width + "x" + height + ".json");
    }

    WarpGrid loadOrCreate(int width, int height) {
        WarpGrid fresh = new WarpGrid(width, height, 8, 6);
        if (!file.isFile()) return fresh;
        try {
            byte[] bytes;
            try (FileInputStream input = new FileInputStream(file)) {
                bytes = new byte[(int)file.length()];
                int offset = 0, count;
                while (offset < bytes.length && (count = input.read(bytes, offset, bytes.length - offset)) != -1) offset += count;
                if (offset != bytes.length) return fresh;
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            if (root.getInt("version") != VERSION || root.getInt("displayWidth") != width
                    || root.getInt("displayHeight") != height) return fresh;
            int columns = root.getInt("columns"), rows = root.getInt("rows");
            WarpGrid loaded = new WarpGrid(width, height, columns, rows);
            JSONArray points = root.getJSONArray("points");
            if (points.length() != loaded.points.length) return fresh;
            for (int i = 0; i < points.length(); i++) {
                JSONObject p = points.getJSONObject(i);
                loaded.points[i] = new WarpGrid.Point((float)p.getDouble("x"), (float)p.getDouble("y"),
                        (float)p.getDouble("u"), (float)p.getDouble("v"), (float)p.getDouble("brightness"));
            }
            return loaded.valid() ? loaded : fresh;
        } catch (Exception ignored) {
            return fresh;
        }
    }

    void save(WarpGrid grid) {
        if (!grid.valid()) throw new IllegalArgumentException("Invalid fusion grid");
        try {
            JSONObject root = new JSONObject();
            root.put("version", VERSION);
            root.put("displayWidth", grid.width);
            root.put("displayHeight", grid.height);
            root.put("columns", grid.columns);
            root.put("rows", grid.rows);
            JSONArray points = new JSONArray();
            for (WarpGrid.Point point : grid.points) {
                JSONObject p = new JSONObject();
                p.put("x", point.x); p.put("y", point.y);
                p.put("u", point.u); p.put("v", point.v);
                p.put("brightness", point.brightness);
                points.put(p);
            }
            root.put("points", points);
            File parent = file.getParentFile();
            if (!parent.exists() && !parent.mkdirs()) throw new IllegalStateException("Cannot create config directory");
            File temp = new File(parent, file.getName() + ".tmp");
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            if (!temp.renameTo(file)) {
                if (file.exists() && !file.delete()) throw new IllegalStateException("Cannot replace config");
                if (!temp.renameTo(file)) throw new IllegalStateException("Cannot save config");
            }
        } catch (Exception e) {
            throw new IllegalStateException("保存融合配置失败", e);
        }
    }
}
