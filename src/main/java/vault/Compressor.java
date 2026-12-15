package vault;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleConsumer;

/** Wraps ffmpeg/ffprobe. Both must be on the PATH. */
public class Compressor {
    /** HEVC/AV1 files below this bitrate (bits per second per megapixel) are not worth re-encoding. */
    private static final double EFFICIENT_BITS_PER_MEGAPIXEL = 1_500_000;

    /** Video encoders. CPU gives the smallest files; the GPU ones are much faster. */
    public enum Encoder {
        CPU("CPU (smallest files)", "CPU"),
        NVENC("NVIDIA GPU (fast)", "NVENC"),
        AMF("AMD GPU (fast)", "AMF"),
        QSV("Intel GPU (fast)", "QSV");

        public final String label, shortName;
        Encoder(String label, String shortName) { this.label = label; this.shortName = shortName; }

        List<String> videoArgs(int crf) {
            String q = String.valueOf(crf);
            return switch (this) {
                case CPU -> List.of("-c:v", "libx265", "-crf", q, "-preset", "medium");
                case NVENC -> List.of("-c:v", "hevc_nvenc", "-preset", "p5", "-rc", "vbr", "-cq", q,
                        "-b:v", "0", "-pix_fmt", "yuv420p");
                case AMF -> List.of("-c:v", "hevc_amf", "-quality", "quality", "-rc", "cqp",
                        "-qp_i", q, "-qp_p", q, "-pix_fmt", "yuv420p");
                case QSV -> List.of("-c:v", "hevc_qsv", "-preset", "slow", "-global_quality", q,
                        "-pix_fmt", "nv12");
            };
        }
    }

    public record Info(String codec, int width, int height, long videoBitrate, long totalBitrate) { }

    public static double durationSec(Path in) throws Exception {
        Process p = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "format=duration",
                "-of", "csv=p=0", in.toString()).redirectErrorStream(true).start();
        try (var r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line = r.readLine();
            p.waitFor();
            return line == null ? 0 : Double.parseDouble(line.trim());
        }
    }

    /** Codec, size and bitrate of the first video stream (null if ffprobe fails). */
    public static Info probe(Path in) {
        try {
            Process p = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=codec_name,width,height,bit_rate",
                    "-show_entries", "format=bit_rate", "-of", "flat", in.toString())
                    .redirectErrorStream(true).start();
            Map<String, String> m = new HashMap<>();
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int i = line.indexOf('=');
                    if (i > 0) m.put(line.substring(0, i), line.substring(i + 1).replace("\"", "").trim());
                }
            }
            p.waitFor();
            return new Info(m.getOrDefault("streams.stream.0.codec_name", ""),
                    (int) num(m.get("streams.stream.0.width")), (int) num(m.get("streams.stream.0.height")),
                    num(m.get("streams.stream.0.bit_rate")), num(m.get("format.bit_rate")));
        } catch (Exception e) { return null; }
    }

    private static long num(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    /** True when re-encoding would gain almost nothing (already HEVC/AV1 at a low bitrate). */
    public static boolean alreadyEfficient(Info i) {
        if (i == null || !(i.codec().equals("hevc") || i.codec().equals("av1"))) return false;
        long br = i.videoBitrate() > 0 ? i.videoBitrate() : i.totalBitrate();
        if (br <= 0 || i.width() <= 0 || i.height() <= 0) return false;
        double megapixels = i.width() * (double) i.height() / 1_000_000.0;
        return br / megapixels < EFFICIENT_BITS_PER_MEGAPIXEL;
    }

    // ---------------- hardware detection ----------------
    /** Test-encodes a tiny clip with each GPU encoder; returns the ones that really work on this PC. */
    public static List<Encoder> detectHardware() {
        List<Encoder> ok = new ArrayList<>();
        for (Encoder e : List.of(Encoder.NVENC, Encoder.AMF, Encoder.QSV)) if (works(e)) ok.add(e);
        return ok;
    }

    private static boolean works(Encoder e) {
        try {
            List<String> c = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=320x240:d=0.3"));
            c.addAll(e.videoArgs(28));
            c.addAll(List.of("-f", "null", "-"));
            Process p = new ProcessBuilder(c).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception ex) { return false; }
    }

    // ---------------- compression ----------------
    /**
     * Re-encodes to HEVC (H.265). Lower CRF = better quality, bigger file (23-28 is typical).
     * If a GPU encoder fails, it is redone on the CPU. Returns the encoder that produced the file.
     */
    public static Encoder compress(Path in, Path out, int crf, Encoder enc,
                                   Cancel cancel, DoubleConsumer progress) throws Exception {
        try {
            run(in, out, crf, enc, cancel, progress);
            return enc;
        } catch (CancellationException e) {
            throw e;
        } catch (IllegalStateException e) {
            if (enc == Encoder.CPU || cancel.isCancelled()) throw e;
            Files.deleteIfExists(out);
            progress.accept(0);
            run(in, out, crf, Encoder.CPU, cancel, progress);
            return Encoder.CPU;
        }
    }

    private static void run(Path in, Path out, int crf, Encoder enc,
                            Cancel cancel, DoubleConsumer progress) throws Exception {
        double total = durationSec(in);
        cancel.check();
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-y", "-i", in.toString()));
        cmd.addAll(enc.videoArgs(crf));
        cmd.addAll(List.of("-tag:v", "hvc1", "-c:a", "aac", "-b:a", "128k",
                "-progress", "pipe:1", "-nostats", out.toString()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        cancel.attach(p);
        try (var r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (cancel.isCancelled()) break;
                if (line.startsWith("out_time_us=") && total > 0) {
                    try {
                        double sec = Long.parseLong(line.substring(12).trim()) / 1_000_000.0;
                        progress.accept(Math.min(1.0, sec / total));
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        int code = p.waitFor();
        if (cancel.isCancelled()) throw new CancellationException("Cancelled");
        if (code != 0) throw new IllegalStateException("FFmpeg failed (is it installed and on PATH?)");
        progress.accept(1.0);
    }
}