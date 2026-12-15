package vault;

import java.nio.file.*;

/** Thumbnails (one small JPG per video, in a "thumbs" folder next to the videos). */
public class Media {
    public static Path thumbPath(Path video) {
        String base = video.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        return video.getParent().resolve("thumbs").resolve(base + ".jpg");
    }

    /** Creates the thumbnail if missing and returns it (null if ffmpeg could not make one). */
    public static Path ensureThumb(Path video, double durationSec) throws Exception {
        Path th = thumbPath(video);
        if (Files.exists(th)) return th;
        Files.createDirectories(th.getParent());
        double t = durationSec > 0 ? Math.min(5, durationSec * 0.1) : 0;
        Process p = new ProcessBuilder("ffmpeg", "-y", "-ss", String.valueOf(t), "-i", video.toString(),
                "-frames:v", "1", "-vf", "scale=420:-2", th.toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
        return Files.exists(th) ? th : null;
    }
}