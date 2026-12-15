package vault;

import java.nio.file.*;
import java.util.Properties;

/** Remembers settings (storage folder, encoder). The small settings file stays in the user's home folder. */
public class Config {
    private static final Path FILE = Path.of(System.getProperty("user.home"), ".videovault.properties");
    private static final Path DEFAULT_D = Path.of("D:\\video-storage");

    /** Old default location, used when drive D: is not available. */
    public static Path fallback() { return Path.of(System.getProperty("user.home"), "VideoVault"); }

    public static boolean isFirstRun() { return !Files.exists(FILE); }

    private static synchronized Properties read() {
        Properties p = new Properties();
        if (Files.exists(FILE)) {
            try (var in = Files.newInputStream(FILE)) { p.load(in); } catch (Exception ignored) { }
        }
        return p;
    }

    public static String get(String key, String def) { return read().getProperty(key, def); }

    public static synchronized void put(String key, String value) {
        Properties p = read();
        p.setProperty(key, value);
        try (var out = Files.newOutputStream(FILE)) { p.store(out, "Video Vault"); } catch (Exception ignored) { }
    }

    public static Path load() {
        String d = get("vault.dir", null);
        if (d != null && !d.isBlank()) return Path.of(d);
        return Files.exists(Path.of("D:\\")) ? DEFAULT_D : fallback();
    }

    public static void save(Path dir) { put("vault.dir", dir.toString()); }
}