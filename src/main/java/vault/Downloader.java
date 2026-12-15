package vault;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.DoubleConsumer;
import java.util.regex.*;

/** Wraps yt-dlp (needs Python + FFmpeg). Can detect, install (pip) and run it. */
public class Downloader {
    private static List<String> cached;
    private static final List<List<String>> CANDIDATES = List.of(
            List.of("yt-dlp"), List.of("python", "-m", "yt_dlp"), List.of("py", "-m", "yt_dlp"));

    private static boolean works(List<String> base) {
        try {
            List<String> c = new ArrayList<>(base);
            c.add("--version");
            Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    public static synchronized List<String> command() {
        if (cached != null) return cached;
        for (var c : CANDIDATES) if (works(c)) { cached = c; return c; }
        return null;
    }

    public static boolean isInstalled() { return command() != null; }

    /** Runs: python -m pip install -U yt-dlp */
    public static void install() throws Exception {
        synchronized (Downloader.class) { cached = null; }
        for (var py : List.of(List.of("python"), List.of("py"))) {
            try {
                List<String> c = new ArrayList<>(py);
                c.addAll(List.of("-m", "pip", "install", "-U", "yt-dlp"));
                Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                if (p.waitFor() == 0 && command() != null) return;
            } catch (IOException ignored) { }
        }
        throw new IllegalStateException(
                "Could not install yt-dlp. Install Python from python.org (tick 'Add Python to PATH'), then try again.");
    }

    /** Downloads best quality into dir and returns the downloaded file. */
    public static Path download(String url, Path dir, Cancel cancel, DoubleConsumer progress) throws Exception {
        List<String> base = command();
        if (base == null) throw new IllegalStateException("yt-dlp is not installed");
        cancel.check();
        List<String> c = new ArrayList<>(base);
        c.addAll(List.of("--no-playlist", "-f", "bv*+ba/b", "--merge-output-format", "mp4",
                "--newline", "--progress", "-o", dir.resolve("%(title).120B.%(ext)s").toString(), url));
        Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
        cancel.attach(p);
        Pattern pct = Pattern.compile("(\\d+(?:\\.\\d+)?)%");
        String last = "";
        try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.isBlank()) last = line;
                if (line.startsWith("[download]")) {
                    Matcher m = pct.matcher(line);
                    if (m.find()) progress.accept(Double.parseDouble(m.group(1)) / 100.0);
                }
            }
        }
        int code = p.waitFor();
        if (cancel.isCancelled()) throw new java.util.concurrent.CancellationException("Cancelled");
        if (code != 0) throw new IllegalStateException("yt-dlp failed: " + last);
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .max(Comparator.comparingLong(f -> f.toFile().length()))
                    .orElseThrow(() -> new IllegalStateException("Nothing was downloaded"));
        }
    }
}
