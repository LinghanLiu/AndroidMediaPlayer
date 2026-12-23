package io.github.linghanliu.player.performance;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import android.util.Log;

final class PerformanceReport {
    private final File output;
    PerformanceReport(File dir) { output = new File(dir, "player-performance.jsonl"); }
    void reset() {
        try (FileWriter writer = new FileWriter(output, false)) { writer.flush(); }
        catch (IOException e) { Log.w("PlayerPerformance", "Cannot reset report", e); }
    }
    void append(String line) {
        try (FileWriter writer = new FileWriter(output, true)) { writer.write(line); writer.write('\n'); }
        catch (IOException e) { Log.w("PlayerPerformance", "Cannot write report", e); }
    }
}
