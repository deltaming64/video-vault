package vault;

import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter;
import uk.co.caprica.vlcj.player.component.EmbeddedMediaPlayerComponent;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleConsumer;

/**
 * Player window (VLC via vlcj). The video fills the window; the title bar and control bar are
 * transparent overlay windows on top of it and hide after HIDE_AFTER_MS of no activity while playing.
 * Remembers the watch position of each video (reported through Listener).
 */
public class Player {
    // ---- tweak here ----
    private static final int HIDE_AFTER_MS = 5_000;   // hide controls after 10 s idle
    private static final int TOP_H = 48;               // overlay heights (px)
    private static final int BOTTOM_H = 100;
    private static final long SAVE_EVERY_MS = 5_000;   // how often the position is saved
    private static final long MIN_RESUME_MS = 5_000;   // less than this: start from the beginning
    private static final long END_MARGIN_MS = 10_000;  // within this of the end: start from the beginning

    private static final Color PANEL = new Color(22, 22, 28);
    private static final Color FG = new Color(238, 238, 242);
    private static final Color DIM = new Color(190, 190, 200);
    private static final Color ACCENT = new Color(64, 156, 255);

    private static final boolean TRANSLUCENT = translucencySupported();

    private static volatile Player current;

    /** Receives watch progress. onProgress may be called from any thread. */
    public interface Listener {
        void onProgress(long id, long positionMs);
        void onClosed();
    }

    private final List<VideoEntry> list;
    private int index;
    private final Listener listener;
    private final Map<Long, Long> resume = new HashMap<>();   // positions saved during this session
    private final EmbeddedMediaPlayerComponent comp;
    private final JFrame frame = new JFrame();
    private final JPanel top = new JPanel(new BorderLayout(10, 0));
    private final JPanel controls = new JPanel(new BorderLayout(0, 0));
    private final JPanel leftPad = new JPanel();
    private final JLabel titleLabel = label(15f, true, FG);
    private final JLabel countLabel = label(13f, false, DIM);
    private final JLabel elapsed = label(12f, false, DIM);
    private final JLabel total = label(12f, false, DIM);
    private final IconButton prev = new IconButton(Ico.PREV, 36);
    private final IconButton playPause = new IconButton(Ico.PAUSE, 46);
    private final IconButton stop = new IconButton(Ico.STOP, 36);
    private final IconButton next = new IconButton(Ico.NEXT, 36);
    private final IconButton muteBtn = new IconButton(Ico.VOL, 32);
    private final BarSlider seekBar;
    private final BarSlider volBar;
    private final Overlay topWin;
    private final Overlay botWin;
    private final javax.swing.Timer idleTimer;
    private final AWTEventListener keys = this::onKey;

    private volatile boolean stopped = true;
    private volatile boolean playing = false;
    private boolean uiVisible = true;
    private boolean muted = false;
    private boolean lastCompact = false, lastTiny = false;
    private int vol = 80;
    private long lastActivity = System.currentTimeMillis();
    private Point lastMouse;
    private long curTime = 0;        // current position of the video being played (EDT only)
    private long lastSave = 0;
    private long ignoreUntil = 0;    // ignore time events right after a new video starts

    private static final Cursor BLANK = Toolkit.getDefaultToolkit().createCustomCursor(
            new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), new Point(0, 0), "blank");

    public static void play(List<VideoEntry> list, int index, Listener listener) {
        SwingUtilities.invokeLater(() -> {
            if (current != null) current.close();
            try {
                current = new Player(list, index, listener);
            } catch (Throwable t) {
                t.printStackTrace();
                JOptionPane.showMessageDialog(null,
                        "VLC could not be started, so player controls are not available.\n"
                        + "Install 64-bit VLC (videolan.org) matching your 64-bit Java.\n\nDetails: " + t);
                try { Desktop.getDesktop().open(new File(list.get(index).path())); }
                catch (Exception ex) { JOptionPane.showMessageDialog(null, "Cannot play: " + ex.getMessage()); }
            }
        });
    }

     public static boolean isOpen() { return current != null; }

    /** Closes the player (saving its position) and waits for it. Used when the app exits. */
    public static void closeCurrent() {
        Runnable r = () -> { if (current != null) current.close(); };
        try {
            if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
        } catch (Exception ignored) { }
    }

    private Player(List<VideoEntry> list, int index, Listener listener) {
        this.list = list;
        this.index = index;
        this.listener = listener;
        comp = new EmbeddedMediaPlayerComponent();
        comp.setBackground(Color.BLACK);
        comp.setPreferredSize(new Dimension(800, 450));

        seekBar = new BarSlider(v -> { if (!stopped) comp.mediaPlayer().controls().setPosition((float) v); });
        volBar = new BarSlider(v -> { muted = false; setVolume((int) Math.round(v * 100)); });
        volBar.setPreferredSize(new Dimension(100, 24));

        // ---- title overlay ----
        top.setOpaque(false);
        top.setBorder(BorderFactory.createEmptyBorder(12, 16, 0, 16));
        top.add(titleLabel, BorderLayout.CENTER);
        top.add(countLabel, BorderLayout.EAST);

        // ---- control overlay ----
        JPanel seekRow = new JPanel(new BorderLayout(10, 0));
        seekRow.setOpaque(false);
        seekRow.add(elapsed, BorderLayout.WEST);
        seekRow.add(seekBar, BorderLayout.CENTER);
        seekRow.add(total, BorderLayout.EAST);

        JPanel centerBtns = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
        centerBtns.setOpaque(false);
        centerBtns.add(prev); centerBtns.add(playPause); centerBtns.add(stop); centerBtns.add(next);
        JPanel volGroup = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 7));
        volGroup.setOpaque(false);
        volGroup.add(muteBtn); volGroup.add(volBar);
        leftPad.setOpaque(false);
        leftPad.setPreferredSize(new Dimension(150, 1));
        JPanel btnRow = new JPanel(new BorderLayout());
        btnRow.setOpaque(false);
        btnRow.add(leftPad, BorderLayout.WEST);
        btnRow.add(centerBtns, BorderLayout.CENTER);
        btnRow.add(volGroup, BorderLayout.EAST);

        controls.setOpaque(false);
        controls.setBorder(BorderFactory.createEmptyBorder(26, 16, 6, 16));
        controls.add(seekRow, BorderLayout.NORTH);
        controls.add(btnRow, BorderLayout.SOUTH);

        // ---- window: the video fills everything ----
        JPanel content = new JPanel(new BorderLayout());
        content.setBackground(Color.BLACK);
        content.add(comp, BorderLayout.CENTER);
        frame.setContentPane(content);
        frame.setMinimumSize(new Dimension(320, 200));
        frame.pack();
        frame.setLocationRelativeTo(null);
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { close(); }
        });
        frame.addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { syncOverlays(); }
            @Override public void componentMoved(ComponentEvent e) { syncOverlays(); }
        });

        topWin = new Overlay(frame, top, true);
        botWin = new Overlay(frame, controls, false);

        // ---- actions ----
        prev.addActionListener(e -> { activity(); step(-1); });
        next.addActionListener(e -> { activity(); step(1); });
        stop.addActionListener(e -> { activity(); saveNow(); comp.mediaPlayer().controls().stop(); });
        playPause.addActionListener(e -> { activity(); togglePlay(); });
        muteBtn.addActionListener(e -> { activity(); muted = !muted; applyAudio(); });

        comp.mediaPlayer().events().addMediaPlayerEventListener(new MediaPlayerEventAdapter() {
            @Override public void playing(MediaPlayer m) {
                stopped = false; playing = true;
                ui(() -> { playPause.setIco(Ico.PAUSE); activity(); });
            }
            @Override public void paused(MediaPlayer m) {
                playing = false;
                ui(() -> { playPause.setIco(Ico.PLAY); saveNow(); });
            }
            @Override public void stopped(MediaPlayer m) {
                stopped = true; playing = false;
                ui(() -> { playPause.setIco(Ico.PLAY); seekBar.setValue(0); elapsed.setText("00:00"); });
            }
            @Override public void finished(MediaPlayer m) {
                stopped = true; playing = false;
                ui(() -> {
                    long id = Player.this.list.get(Player.this.index).id();
                    Player.this.resume.put(id, 0L);               // watched to the end
                    Player.this.listener.onProgress(id, 0);
                    curTime = 0;
                    if (Player.this.index < Player.this.list.size() - 1) step(1);
                    else { playPause.setIco(Ico.PLAY); seekBar.setValue(0); }
                });
            }
            @Override public void error(MediaPlayer m) {
                stopped = true; playing = false;
                ui(() -> titleLabel.setText("Cannot play this file"));
            }
            @Override public void videoOutput(MediaPlayer m, int newCount) {
                Dimension d = m.video().videoDimension();
                if (newCount > 0 && d != null) ui(() -> fitToVideo(d));
            }
            @Override public void timeChanged(MediaPlayer m, long t) {
                long len = m.status().length();
                float pos = m.status().position();
                ui(() -> {
                    seekBar.setValue(pos); elapsed.setText(fmt(t)); total.setText(fmt(len));
                    long now = System.currentTimeMillis();
                    if (now < ignoreUntil) return;               // stale event from the previous video
                    curTime = t;
                    if (now - lastSave > SAVE_EVERY_MS) { lastSave = now; saveNow(); }
                });
            }
        });

        Toolkit.getDefaultToolkit().addAWTEventListener(keys, AWTEvent.KEY_EVENT_MASK);
        idleTimer = new javax.swing.Timer(250, e -> tick());

        frame.setVisible(true);
        syncOverlays();
        topWin.setVisible(true);
        botWin.setVisible(true);
        idleTimer.start();
        start();
    }

    // ---------------- playback ----------------
    private void start() {
        VideoEntry v = list.get(index);
        frame.setTitle(v.name());
        titleLabel.setText(v.name());
        countLabel.setText((index + 1) + " / " + list.size());

        long startMs = resume.getOrDefault(v.id(), v.positionMs());
        long durMs = v.durationSec() * 1000;
        boolean resumeOk = startMs > MIN_RESUME_MS && (durMs <= 0 || startMs < durMs - END_MARGIN_MS);
        curTime = 0;
        lastSave = System.currentTimeMillis();
        ignoreUntil = lastSave + 800;
        if (resumeOk)
            comp.mediaPlayer().media().play(v.path(), ":start-time=" + String.format(Locale.ROOT, "%.1f", startMs / 1000.0));
        else
            comp.mediaPlayer().media().play(v.path());

        applyAudio();
        prev.setEnabled(index > 0);
        next.setEnabled(index < list.size() - 1);
        activity();
    }

    private void step(int delta) {
        int i = index + delta;
        if (i < 0 || i >= list.size()) return;
        saveNow();
        index = i;
        start();
    }

    /** Saves the position of the current video (EDT only). Skipped until a real position is known. */
    private void saveNow() {
        if (curTime <= 0) return;
        long id = list.get(index).id();
        resume.put(id, curTime);
        listener.onProgress(id, curTime);
    }

    private void togglePlay() {
        if (stopped) start();
        else comp.mediaPlayer().controls().setPause(comp.mediaPlayer().status().isPlaying());
    }

    private void skip(long ms) { if (!stopped) comp.mediaPlayer().controls().skipTime(ms); }

    private void setVolume(int v) { vol = Math.max(0, Math.min(100, v)); applyAudio(); }

    private void applyAudio() {
        comp.mediaPlayer().audio().setVolume(vol);
        comp.mediaPlayer().audio().setMute(muted);
        muteBtn.setIco(muted || vol == 0 ? Ico.MUTE : Ico.VOL);
        volBar.setValue(muted ? 0 : vol / 100.0);
    }

    /** Sizes the window to the video (kept small: max 60% of the screen, 960 px wide). */
    private void fitToVideo(Dimension d) {
        if (d.width <= 0 || d.height <= 0 || (frame.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0) return;
        Rectangle scr = frame.getGraphicsConfiguration().getBounds();
        double s = Math.min(Math.min(scr.width * 0.6, 960) / d.width, (scr.height * 0.6) / d.height);
        s = Math.min(s, 1.0);
        int w = (int) Math.round(d.width * s), h = (int) Math.round(d.height * s);
        if (w < 320) { w = 320; h = (int) Math.round(320.0 * d.height / d.width); }
        comp.setPreferredSize(new Dimension(w, h));
        frame.pack();
        frame.setLocationRelativeTo(null);
        syncOverlays();
    }

    // ---------------- overlays: position, compact layout, auto-hide ----------------
    private void syncOverlays() {
        if (!frame.isShowing()) return;
        Container cp = frame.getContentPane();
        Point p = cp.getLocationOnScreen();
        int w = cp.getWidth(), h = cp.getHeight();
        if (w <= 0 || h <= 0) return;

        boolean compact = w < 620, tiny = w < 470;
        if (compact != lastCompact || tiny != lastTiny) {
            lastCompact = compact; lastTiny = tiny;
            volBar.setVisible(!compact);
            leftPad.setPreferredSize(new Dimension(compact ? 40 : 150, 1));
            elapsed.setVisible(!tiny);
            total.setVisible(!tiny);
            stop.setVisible(!tiny);
            controls.revalidate();
        }
        Rectangle t = new Rectangle(p.x, p.y, w, TOP_H);
        Rectangle b = new Rectangle(p.x, p.y + h - BOTTOM_H, w, BOTTOM_H);
        if (!topWin.getBounds().equals(t)) topWin.setBounds(t);
        if (!botWin.getBounds().equals(b)) botWin.setBounds(b);
    }

    /** The video surface is a native window and swallows Java mouse events, so the pointer is polled. */
    private void tick() {
        if (!frame.isShowing()) return;
        syncOverlays();
        PointerInfo pi = MouseInfo.getPointerInfo();
        if (pi != null) {
            Point p = pi.getLocation();
            if (!p.equals(lastMouse)) {
                lastMouse = p;
                if (frame.getBounds().contains(p)) activity();
            }
        }
        if (!playing) { showUi(true); return; }           // paused / stopped: keep controls visible
        if (uiVisible && System.currentTimeMillis() - lastActivity >= HIDE_AFTER_MS) showUi(false);
    }

    private void activity() {
        lastActivity = System.currentTimeMillis();
        showUi(true);
    }

    private void showUi(boolean visible) {
        if (visible == uiVisible) return;
        uiVisible = visible;
        if (visible) syncOverlays();
        topWin.setVisible(visible);
        botWin.setVisible(visible);
        Cursor c = visible ? Cursor.getDefaultCursor() : BLANK;
        frame.setCursor(c);
        comp.setCursor(c);
    }

    // ---------------- keyboard ----------------
    private void onKey(AWTEvent ev) {
        if (!(ev instanceof KeyEvent k) || k.getID() != KeyEvent.KEY_PRESSED || !frame.isActive()) return;
        activity();
        switch (k.getKeyCode()) {
            case KeyEvent.VK_SPACE -> togglePlay();
            case KeyEvent.VK_LEFT -> skip(-10_000);
            case KeyEvent.VK_RIGHT -> skip(10_000);
            case KeyEvent.VK_UP -> { muted = false; setVolume(vol + 5); }
            case KeyEvent.VK_DOWN -> setVolume(vol - 5);
            case KeyEvent.VK_M -> { muted = !muted; applyAudio(); }
            case KeyEvent.VK_N -> step(1);
            case KeyEvent.VK_P -> step(-1);
            case KeyEvent.VK_F -> frame.setExtendedState(
                    (frame.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0 ? Frame.NORMAL : Frame.MAXIMIZED_BOTH);
            case KeyEvent.VK_ESCAPE -> close();
            default -> { }
        }
    }

    // ---------------- helpers ----------------
    private static boolean translucencySupported() {
        try {
            return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
        } catch (Throwable t) { return false; }
    }

    private static void ui(Runnable r) { SwingUtilities.invokeLater(r); }

    private static JLabel label(float size, boolean bold, Color c) {
        JLabel l = new JLabel(" ");
        l.setFont(new Font(Font.SANS_SERIF, bold ? Font.BOLD : Font.PLAIN, Math.round(size)));
        l.setForeground(c);
        return l;
    }

    private static String fmt(long ms) {
        long s = Math.max(0, ms) / 1000;
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
                         : String.format("%02d:%02d", s / 60, s % 60);
    }

    private void close() {
        saveNow();
        idleTimer.stop();
        Toolkit.getDefaultToolkit().removeAWTEventListener(keys);
        topWin.dispose();
        botWin.dispose();
        comp.release();
        frame.dispose();
        if (current == this) current = null;
        try { listener.onClosed(); } catch (Exception ignored) { }
    }

    // ---------------- custom widgets ----------------
    private enum Ico { PLAY, PAUSE, STOP, PREV, NEXT, VOL, MUTE }

    /** Transparent window (never takes focus) that floats over the video with a soft gradient. */
    private static class Overlay extends JWindow {
        Overlay(Window owner, JComponent content, boolean fadeDown) {
            super(owner);
            setFocusableWindowState(false);
            JPanel bg = new JPanel(new BorderLayout()) {
                @Override protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    g.setComposite(AlphaComposite.Src);
                    if (TRANSLUCENT) {
                        Color solid = new Color(0, 0, 0, 205), clear = new Color(0, 0, 0, 0);
                        g.setPaint(fadeDown ? new GradientPaint(0, 0, solid, 0, getHeight(), clear)
                                            : new GradientPaint(0, 0, clear, 0, getHeight(), solid));
                    } else {
                        g.setPaint(PANEL);
                    }
                    g.fillRect(0, 0, getWidth(), getHeight());
                    g.dispose();
                }
            };
            bg.setOpaque(false);
            bg.add(content, BorderLayout.CENTER);
            setContentPane(bg);
            if (TRANSLUCENT) setBackground(new Color(0, 0, 0, 0));
        }
    }

    /** Round icon button; icons are drawn with Java2D, so no font/glyph problems. */
    private static class IconButton extends JButton {
        private Ico ico;
        private boolean hover;

        IconButton(Ico ico, int size) {
            this.ico = ico;
            setPreferredSize(new Dimension(size, size));
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        void setIco(Ico i) { ico = i; repaint(); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2;
            if (hover && isEnabled()) {
                g.setColor(new Color(255, 255, 255, 40));
                g.fillOval(1, 1, w - 2, h - 2);
            }
            g.setColor(isEnabled() ? FG : new Color(255, 255, 255, 70));
            double s = w * 0.30;
            switch (ico) {
                case PLAY -> {
                    Path2D p = new Path2D.Double();
                    p.moveTo(cx - s * 0.7, cy - s); p.lineTo(cx + s, cy); p.lineTo(cx - s * 0.7, cy + s);
                    p.closePath();
                    g.fill(p);
                }
                case PAUSE -> {
                    g.fill(new RoundRectangle2D.Double(cx - s * 0.85, cy - s, s * 0.6, s * 2, 3, 3));
                    g.fill(new RoundRectangle2D.Double(cx + s * 0.25, cy - s, s * 0.6, s * 2, 3, 3));
                }
                case STOP -> g.fill(new RoundRectangle2D.Double(cx - s * 0.8, cy - s * 0.8, s * 1.6, s * 1.6, 4, 4));
                case PREV -> {
                    g.fill(new RoundRectangle2D.Double(cx - s, cy - s * 0.85, s * 0.28, s * 1.7, 2, 2));
                    Path2D p = new Path2D.Double();
                    p.moveTo(cx + s, cy - s * 0.85); p.lineTo(cx - s * 0.55, cy); p.lineTo(cx + s, cy + s * 0.85);
                    p.closePath();
                    g.fill(p);
                }
                case NEXT -> {
                    g.fill(new RoundRectangle2D.Double(cx + s * 0.72, cy - s * 0.85, s * 0.28, s * 1.7, 2, 2));
                    Path2D p = new Path2D.Double();
                    p.moveTo(cx - s, cy - s * 0.85); p.lineTo(cx + s * 0.55, cy); p.lineTo(cx - s, cy + s * 0.85);
                    p.closePath();
                    g.fill(p);
                }
                case VOL, MUTE -> {
                    Path2D p = new Path2D.Double();
                    p.moveTo(cx - s, cy - s * 0.4); p.lineTo(cx - s * 0.5, cy - s * 0.4);
                    p.lineTo(cx + s * 0.1, cy - s * 0.9); p.lineTo(cx + s * 0.1, cy + s * 0.9);
                    p.lineTo(cx - s * 0.5, cy + s * 0.4); p.lineTo(cx - s, cy + s * 0.4);
                    p.closePath();
                    g.fill(p);
                    g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    if (ico == Ico.VOL) {
                        g.draw(new Arc2D.Double(cx + s * 0.1, cy - s * 0.45, s * 0.7, s * 0.9, -45, 90, Arc2D.OPEN));
                        g.draw(new Arc2D.Double(cx + s * 0.1, cy - s * 0.85, s * 1.2, s * 1.7, -45, 90, Arc2D.OPEN));
                    } else {
                        g.draw(new Line2D.Double(cx + s * 0.5, cy - s * 0.4, cx + s * 1.2, cy + s * 0.4));
                        g.draw(new Line2D.Double(cx + s * 0.5, cy + s * 0.4, cx + s * 1.2, cy - s * 0.4));
                    }
                }
            }
            g.dispose();
        }
    }

    /** Thin modern slider (0..1) used for both the seek bar and the volume. */
    private static class BarSlider extends JComponent {
        private static final int PAD = 8;
        private double value;
        private boolean hover, drag;
        private final DoubleConsumer onChange;

        BarSlider(DoubleConsumer onChange) {
            this.onChange = onChange;
            setPreferredSize(new Dimension(200, 24));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFocusable(false);
            MouseAdapter m = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { drag = true; move(e); }
                @Override public void mouseDragged(MouseEvent e) { move(e); }
                @Override public void mouseReleased(MouseEvent e) { drag = false; repaint(); }
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            };
            addMouseListener(m);
            addMouseMotionListener(m);
        }

        private void move(MouseEvent e) {
            double w = Math.max(1, getWidth() - 2 * PAD);
            value = Math.max(0, Math.min(1, (e.getX() - PAD) / w));
            repaint();
            onChange.accept(value);
        }

        /** Programmatic update; ignored while the user is dragging. */
        void setValue(double v) {
            if (drag) return;
            value = Math.max(0, Math.min(1, v));
            repaint();
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth() - 2 * PAD, cy = getHeight() / 2;
            int th = (hover || drag) ? 6 : 4;
            g.setColor(new Color(255, 255, 255, 70));
            g.fillRoundRect(PAD, cy - th / 2, w, th, th, th);
            int filled = (int) Math.round(w * value);
            g.setColor(ACCENT);
            g.fillRoundRect(PAD, cy - th / 2, filled, th, th, th);
            if (hover || drag) {
                g.setColor(Color.WHITE);
                g.fillOval(PAD + filled - 6, cy - 6, 12, 12);
            }
            g.dispose();
        }
    }
}