package vault;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

public class VaultDb {
    private final String url;

    public VaultDb(Path dir) throws SQLException {
        url = "jdbc:sqlite:" + dir.resolve("vault.db");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS videos(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "name TEXT, original_size INTEGER, compressed_size INTEGER, path TEXT)");
            for (String col : new String[]{"duration INTEGER DEFAULT 0", "favorite INTEGER DEFAULT 0",
                                           "resume_ms INTEGER DEFAULT 0", "last_played INTEGER DEFAULT 0",
                                           "tags TEXT DEFAULT ''"}) {
                try { s.execute("ALTER TABLE videos ADD COLUMN " + col); } catch (SQLException ignored) { }
            }
        }
    }

    private void exec(String sql, Object... args) throws SQLException {
        try (Connection c = DriverManager.getConnection(url); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            p.executeUpdate();
        }
    }

    public void add(String name, long orig, long comp, String path, long durationSec, boolean fav) throws SQLException {
        exec("INSERT INTO videos(name,original_size,compressed_size,path,duration,favorite) VALUES(?,?,?,?,?,?)",
                name, orig, comp, path, durationSec, fav ? 1 : 0);
    }

    /** Inserts a complete copy of a video (used when moving the vault to another folder). */
    public void addFull(VideoEntry v, String path) throws SQLException {
        exec("INSERT INTO videos(name,original_size,compressed_size,path,duration,favorite,resume_ms,last_played,tags)"
                + " VALUES(?,?,?,?,?,?,?,?,?)",
                v.name(), v.originalSize(), v.compressedSize(), path, v.durationSec(),
                v.favorite() ? 1 : 0, v.positionMs(), v.lastPlayed(), v.tags() == null ? "" : v.tags());
    }

    public List<VideoEntry> all() throws SQLException {
        List<VideoEntry> list = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url);
             ResultSet r = c.createStatement().executeQuery("SELECT * FROM videos ORDER BY id DESC")) {
            while (r.next()) {
                String tags = r.getString("tags");
                list.add(new VideoEntry(r.getLong("id"), r.getString("name"), r.getLong("original_size"),
                        r.getLong("compressed_size"), r.getString("path"), r.getLong("duration"),
                        r.getInt("favorite") == 1, r.getLong("resume_ms"), r.getLong("last_played"),
                        tags == null ? "" : tags));
            }
        }
        return list;
    }

    public void delete(long id) throws SQLException { exec("DELETE FROM videos WHERE id=?", id); }
    public void rename(long id, String name) throws SQLException { exec("UPDATE videos SET name=? WHERE id=?", name, id); }
    public void setFavorite(long id, boolean f) throws SQLException { exec("UPDATE videos SET favorite=? WHERE id=?", f ? 1 : 0, id); }
    public void setDuration(long id, long sec) throws SQLException { exec("UPDATE videos SET duration=? WHERE id=?", sec, id); }
    public void setTags(long id, String tags) throws SQLException { exec("UPDATE videos SET tags=? WHERE id=?", tags, id); }

    /** Saves the watch position (0 = finished or cleared). */
    public void setProgress(long id, long positionMs) throws SQLException {
        exec("UPDATE videos SET resume_ms=?, last_played=? WHERE id=?", positionMs, System.currentTimeMillis(), id);
    }
}