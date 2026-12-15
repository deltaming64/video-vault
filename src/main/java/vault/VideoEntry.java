package vault;

import java.util.ArrayList;
import java.util.List;

public record VideoEntry(long id, String name, long originalSize, long compressedSize,
                         String path, long durationSec, boolean favorite,
                         long positionMs, long lastPlayed, String tags) {
    public double savedPercent() {
        return originalSize == 0 ? 0 : 100.0 * (originalSize - compressedSize) / originalSize;
    }

    public List<String> tagList() { return parseTags(tags); }

    /** "family, #trip;2024" -> [family, trip, 2024] (no duplicates, case-insensitive). */
    public static List<String> parseTags(String raw) {
        List<String> r = new ArrayList<>();
        if (raw == null) return r;
        for (String s : raw.split("[,;]")) {
            String t = s.trim().replaceFirst("^#+", "").trim();
            if (!t.isEmpty() && r.stream().noneMatch(x -> x.equalsIgnoreCase(t))) r.add(t);
        }
        return r;
    }

    public static String joinTags(List<String> t) { return String.join(",", t); }
}