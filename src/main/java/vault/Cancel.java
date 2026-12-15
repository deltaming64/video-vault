package vault;

import java.util.concurrent.CancellationException;

/** Cancel switch shared by a job and the external process (ffmpeg / yt-dlp) it is running. */
public class Cancel {
    private volatile boolean cancelled;
    private volatile Process proc;

    public void attach(Process p) { proc = p; if (cancelled) kill(p); }

    public void cancel() {
        cancelled = true;
        Process p = proc;
        if (p != null) kill(p);
    }

    public boolean isCancelled() { return cancelled; }

    public void check() { if (cancelled) throw new CancellationException("Cancelled"); }

    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);   // e.g. ffmpeg started by yt-dlp
        p.destroyForcibly();
    }
}