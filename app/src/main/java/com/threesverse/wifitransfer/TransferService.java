package com.threesverse.wifitransfer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Foreground service that streams a picked SAF folder to the PC receiver
 * over the local WiFi network.
 *
 * Speed: 6 parallel keep-alive file streams + 2 MB buffers (multiple TCP
 * flows fill lossy/high-latency WiFi much better than one, and reusing
 * connections removes per-file handshake overhead). Reliability: foreground
 * service + wake locks keep Android from killing long (128 GB class)
 * transfers, per-file retry, and a size-based manifest lets a new run skip
 * everything already on the PC.
 */
public class TransferService extends Service {

    public static final String ACTION_START = "com.threesverse.wifitransfer.START";
    public static final String ACTION_PAUSE = "com.threesverse.wifitransfer.PAUSE";
    public static final String ACTION_RESUME = "com.threesverse.wifitransfer.RESUME";
    public static final String ACTION_STOP = "com.threesverse.wifitransfer.STOP";

    private static final String CHANNEL_ID = "transfer";
    private static final int NOTIF_ID = 1001;
    private static final int WORKERS = 8;
    /** v1.6.0: files above this go as parallel byte ranges (PC 1.6.0+). */
    private static final long CHUNK_MIN_FILE = 48L << 20;
    private static final long CHUNK = 16L << 20;
    private static final int RETRIES = 3;
    private static final int BUF = 2 << 20; // 2 MB

    /** Live transfer state polled by MainActivity (500 ms). */
    public static final class State {
        public static final int IDLE = 0, SCANNING = 1, TRANSFERRING = 2,
                PAUSED = 3, DONE = 4, ERROR = 5;
        public volatile int phase = IDLE;
        public volatile String message = "";
        public volatile String currentFile = "";
        public volatile long currentBytes = 0, currentSize = 0;
        public volatile int filesTotal = 0, filesDone = 0, filesSkipped = 0, filesFailed = 0;
        public volatile long bytesTotal = 0, bytesDone = 0, bytesPerSec = 0;
        public volatile String error = "";
        public final void reset() {
            phase = IDLE; message = ""; currentFile = ""; currentBytes = 0; currentSize = 0;
            filesTotal = 0; filesDone = 0; filesSkipped = 0; filesFailed = 0;
            bytesTotal = 0; bytesDone = 0; bytesPerSec = 0; error = "";
        }
    }

    public static final State STATE = new State();

    private ContentResolver cr;
    private String host;
    private int port;
    private UriHolder holder;
    private String[] intentDirs;
    private String[] intentFiles;
    /** v1.4.9: items unticked inside an included folder (relative paths). */
    private Set<String> exclDirs = new HashSet<>();
    private Set<String> exclFiles = new HashSet<>();

    private final ArrayDeque<SafTree.Entry> queue = new ArrayDeque<>();
    private final Map<String, Long> manifest = new HashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    /** Monotonic bytes written to the network, including retry traffic. */
    private final AtomicLong wireBytes = new AtomicLong();
    /** One reusable 2 MB buffer per worker avoids sustained GC during many files. */
    private final ThreadLocal<byte[]> uploadBuffer =
            ThreadLocal.withInitial(() -> new byte[BUF]);
    private ExecutorService pool;
    /** PC advertised /chunk support in /hello. */
    private volatile boolean pcChunks = false;
    private Thread manager;

    private volatile boolean paused = false;
    private volatile boolean cancelled = false;
    private long speedSampleAt;
    private long speedSampleBytes;
    private double smoothedBytesPerSec;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private NotificationManager notifMgr;

    /** Keeps (treeUri, host, port) so RESUME after pause needs no extras re-check. */
    private static final class UriHolder {
        String treeUri; String host; int port;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // HttpURLConnection pools keep-alive connections per host; raise the
        // default pool cap (5) so all parallel workers can reuse connections.
        System.setProperty("http.maxConnections", String.valueOf(WORKERS + 4));
        notifMgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                "WiFi Transfer", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Progress of the folder transfer to your PC");
        notifMgr.createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_STOP;
        if (ACTION_START.equals(action)) {
            startAsForeground("Preparing transfer…");
            acquireLocks();
            cr = getContentResolver();
            cancelled = false;
            paused = false;
            holder = new UriHolder();
            holder.treeUri = intent.getStringExtra("treeUri");
            holder.host = intent.getStringExtra("host");
            holder.port = intent.getIntExtra("port", 8765);
            intentDirs = intent.getStringArrayExtra("selDirs");
            intentFiles = intent.getStringArrayExtra("selFiles");
            exclDirs = toSet(intent.getStringArrayExtra("exclDirs"));
            exclFiles = toSet(intent.getStringArrayExtra("exclFiles"));
            STATE.reset();
            wireBytes.set(0L);
            // Guard: a broken intent (missing host/port) must never surface as
            // a confusing "Could not reach PC address null:0" network error.
            if (holder.host == null || holder.host.trim().isEmpty() || holder.port <= 0) {
                STATE.phase = State.ERROR;
                STATE.error = "Internal error: PC address was not passed to the transfer. "
                        + "Please fully close the app, reopen it, and press Start Transfer again.";
                STATE.message = "Error: " + STATE.error;
                notify("Transfer error");
                stopForegroundService();
                return START_NOT_STICKY;
            }
            startManager();
        } else if (ACTION_PAUSE.equals(action)) {
            paused = true;
            STATE.phase = State.PAUSED;
            STATE.message = "Paused - tap Resume to continue.";
            notify("Paused - tap Resume to continue");
        } else if (ACTION_RESUME.equals(action)) {
            paused = false;
            STATE.phase = State.TRANSFERRING;
            notify("Resuming transfer…");
        } else if (ACTION_STOP.equals(action)) {
            cancelled = true;
            paused = false;
        }
        return START_NOT_STICKY;
    }

    private void startAsForeground(String text) {
        Notification n = buildNotification(text, 0, 0);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "3SVerse:WifiXfer");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "3SVerse:WifiXferLock");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    private Notification buildNotification(String text, long done, long total) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("3SVerse WiFi Transfer")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (total > 0) {
            b.setProgress((int) Math.min(total, Integer.MAX_VALUE),
                    (int) Math.min(done, Integer.MAX_VALUE), false);
        }
        return b.build();
    }

    private void notify(String text) {
        notifMgr.notify(NOTIF_ID, buildNotification(text, STATE.bytesDone, STATE.bytesTotal));
    }

    private void notifyProgress() {
        String text = STATE.filesDone + "/" + STATE.filesTotal + " files • "
                + human(STATE.bytesDone) + " / " + human(STATE.bytesTotal)
                + " • " + human(STATE.bytesPerSec) + "/s";
        notifMgr.notify(NOTIF_ID, buildNotification(text, STATE.bytesDone, STATE.bytesTotal));
    }

    /** Null-safe String[] to set (exclusion intent extras). */
    private static Set<String> toSet(String[] a) {
        Set<String> s = new HashSet<>();
        if (a != null) java.util.Collections.addAll(s, a);
        return s;
    }

    private static String human(long b) {
        if (b < 1024) return b + " B";
        double v = b;
        for (String u : new String[]{"KB", "MB", "GB", "TB"}) {
            v /= 1024.0;
            if (v < 1024) return String.format(java.util.Locale.US, "%.1f %s", v, u);
        }
        return String.format(java.util.Locale.US, "%.1f PB", v / 1024.0);
    }

    // ------------------------------------------------------------------
    // Manager: scan -> manifest -> dispatch -> wait -> done
    // ------------------------------------------------------------------

    private void startManager() {
        manager = new Thread(this::runManager, "xfer-manager");
        manager.start();
    }

    private void runManager() {
        try {
            // Phase 1: hello (PC reachable?)
            STATE.phase = State.SCANNING;
            STATE.message = "Connecting to the PC…";
            JSONObject hello = httpGetJson("/hello");
            if (hello == null || !hello.optBoolean("ok")) {
                throw new Exception("PC unreachable at " + holder.host + ":" + holder.port
                        + ". Run the PC app (v1.3 or newer) on the same WiFi and click "
                        + "'Yes' on the Windows firewall prompt, then press Test first.");
            }

            // Phase 2: build file list from the user's selection
            STATE.message = "Scanning folders…";
            List<SafTree.Entry> all = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            final int[] lastScan = {0};
            SafTree.ScanProgress cb = count -> {
                lastScan[0] = count;
                STATE.message = "Scanning folders… " + count + " files found";
            };
            Uri tree = Uri.parse(holder.treeUri);
            String[] selDirs = intentDirs;
            if (selDirs != null) {
                for (String d : selDirs) {
                    if (cancelled) return;
                    String[] p = d.split("\t", 2);
                    if (p.length < 2) continue;
                    SafTree.walkSubtree(cr, tree, p[0], p[1], all, seen, cb, exclDirs, exclFiles);
                }
            }
            String[] selFiles = intentFiles;
            if (selFiles != null) {
                for (String f : selFiles) {
                    String[] p = f.split("\t");
                    if (p.length < 3) continue;
                    if (!seen.add(p[1])) continue;
                    try {
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, p[0]);
                        all.add(new SafTree.Entry(p[1], docUri, Long.parseLong(p[2])));
                    } catch (Exception ignore) {
                    }
                }
            }
            STATE.filesTotal = all.size();
            long total = 0;
            for (SafTree.Entry e : all) total += e.size;
            STATE.bytesTotal = total;
            STATE.message = all.size() + " files • " + human(total);
            if (all.isEmpty()) {
                STATE.phase = State.DONE;
                STATE.message = "No files found (empty folder).";
                stopForegroundService();
                return;
            }

            // Phase 3: manifest - resume support (skip what PC already has)
            Map<String, Long> pc = fetchManifest();
            JSONObject hello = httpGetJson("/hello");
            org.json.JSONArray caps = hello == null ? null : hello.optJSONArray("caps");
            pcChunks = false;
            for (int i = 0; caps != null && i < caps.length(); i++) {
                if ("chunk".equals(caps.optString(i))) pcChunks = true;
            }
            // v1.6.0: tell the PC what is coming (minus what it already has)
            // so its dashboard can show a live progress bar + ETA.
            try {
                long planBytes = 0;
                int planFiles = 0;
                for (SafTree.Entry e : all) {
                    Long have = pc == null ? null : pc.get(e.relPath);
                    if (have != null && have == e.size) continue;
                    planBytes += e.size;
                    planFiles++;
                }
                JSONObject plan = new JSONObject();
                plan.put("files", planFiles);
                plan.put("bytes", planBytes);
                httpPostJson("/plan", plan.toString());
            } catch (Exception ignore) {
            }
            synchronized (manifest) {
                manifest.clear();
                if (pc != null) manifest.putAll(pc);
            }

            // Phase 4: queue + dispatch
            synchronized (queue) {
                queue.clear();
                queue.addAll(all);
            }
            STATE.phase = State.TRANSFERRING;
            pool = Executors.newFixedThreadPool(WORKERS);
            resetSpeedSample();
            dispatchLoop();

            if (cancelled) {
                STATE.phase = State.IDLE;
                STATE.message = "Transfer stopped. Press Start again to resume the remaining files.";
            } else {
                STATE.phase = State.DONE;
                STATE.message = "Done! " + STATE.filesDone + " files sent, "
                        + STATE.filesSkipped + " were already on the PC, "
                        + STATE.filesFailed + " failed.";
                try {
                    JSONObject done = new JSONObject();
                    done.put("files", STATE.filesDone);
                    done.put("bytes", STATE.bytesDone);
                    httpPostJson("/done", done.toString());
                } catch (Exception ignore) {
                }
                notify("Transfer complete");
            }
        } catch (Exception e) {
            STATE.phase = State.ERROR;
            STATE.error = e.getMessage() == null ? e.toString() : e.getMessage();
            STATE.message = "Error: " + STATE.error;
            notify("Transfer error");
        } finally {
            shutdownPool();
            stopForegroundService();
        }
    }

    private void dispatchLoop() throws InterruptedException {
        long lastNotif = 0;

        while (true) {
            if (cancelled) return;
            if (paused) {
                Thread.sleep(300);
                resetSpeedSample();
                continue;
            }
            SafTree.Entry e;
            synchronized (queue) {
                e = queue.pollFirst();
            }
            if (e == null) {
                if (inFlight.get() == 0) break; // everything dispatched + finished
                Thread.sleep(150);
                tickSpeed();
                continue;
            }

            boolean have = false;
            synchronized (manifest) {
                Long sz = manifest.get(e.relPath);
                have = sz != null && sz == e.size;
            }
            if (have) {
                synchronized (STATE) {
                    STATE.filesSkipped++;
                    STATE.filesDone++; // count as processed
                    STATE.bytesDone += e.size;
                }
                continue;
            }

            STATE.currentFile = e.relPath;
            STATE.currentSize = e.size;
            STATE.currentBytes = 0;
            final SafTree.Entry entry = e;
            if (pcChunks && e.size >= CHUNK_MIN_FILE) {
                // One big file = many parallel streams. A single TCP stream
                // over WiFi stalls on airtime/latency; 8 ranges keep the
                // link full the way download accelerators do.
                final int parts = (int) ((e.size + CHUNK - 1) / CHUNK);
                final AtomicInteger left = new AtomicInteger(parts);
                final java.util.concurrent.atomic.AtomicBoolean failed =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                for (int i = 0; i < parts; i++) {
                    final long off = i * CHUNK;
                    final long len = Math.min(CHUNK, e.size - off);
                    inFlight.incrementAndGet();
                    pool.execute(() -> {
                        try {
                            if (failed.get() || cancelled) return;
                            if (!rangeWithRetry(entry, off, len)) failed.set(true);
                        } finally {
                            if (left.decrementAndGet() == 0) finishChunked(entry, failed.get());
                            inFlight.decrementAndGet();
                        }
                    });
                }
            } else {
                inFlight.incrementAndGet();
                pool.execute(() -> {
                    try {
                        uploadWithRetry(entry);
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
            }

            long now = System.currentTimeMillis();
            if (now - lastNotif > 600) {
                lastNotif = now;
                tickSpeed();
                notifyProgress();
            }
        }
        // drain tail (last in-flight files)
        while (inFlight.get() > 0 && !cancelled) {
            Thread.sleep(150);
            tickSpeed();
            notifyProgress();
        }
        STATE.bytesPerSec = 0;
    }

    private long currentWireBytes() {
        return wireBytes.get();
    }

    private void resetSpeedSample() {
        speedSampleAt = SystemClock.elapsedRealtime();
        speedSampleBytes = currentWireBytes();
        smoothedBytesPerSec = 0;
        STATE.bytesPerSec = 0;
    }

    /** Rolling link speed, not the declining average since transfer start. */
    private void tickSpeed() {
        long now = SystemClock.elapsedRealtime();
        long dt = now - speedSampleAt;
        if (dt < 750) return;
        long current = currentWireBytes();
        long db = Math.max(0, current - speedSampleBytes);
        double instant = db * 1000.0 / Math.max(1L, dt);
        smoothedBytesPerSec = smoothedBytesPerSec <= 0
                ? instant
                : (smoothedBytesPerSec * 0.65) + (instant * 0.35);
        STATE.bytesPerSec = Math.max(0L, Math.round(smoothedBytesPerSec));
        speedSampleAt = now;
        speedSampleBytes = current;
    }

    private void shutdownPool() {
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void stopForegroundService() {
        releaseLocks();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
    }

    // ------------------------------------------------------------------
    // Upload with retries
    // ------------------------------------------------------------------

    private void uploadWithRetry(SafTree.Entry e) {
        Exception last = null;
        for (int attempt = 1; attempt <= RETRIES && !cancelled; attempt++) {
            try {
                uploadOnce(e);
                synchronized (STATE) {
                    STATE.filesDone++;
                    STATE.bytesDone += e.size;
                }
                synchronized (manifest) {
                    manifest.put(e.relPath, e.size);
                }
                return;
            } catch (Exception ex) {
                last = ex;
                try {
                    Thread.sleep(1200L * attempt);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        if (!cancelled) {
            STATE.filesFailed++;
            STATE.message = "Fail: " + e.relPath
                    + (last != null ? " (" + last.getMessage() + ")" : "");
        }
    }

    private boolean rangeWithRetry(SafTree.Entry e, long off, long len) {
        Exception last = null;
        for (int attempt = 1; attempt <= RETRIES + 1 && !cancelled; attempt++) {
            try {
                uploadRange(e, off, len);
                synchronized (STATE) {
                    STATE.bytesDone += len;
                }
                return true;
            } catch (Exception ex) {
                last = ex;
                try {
                    Thread.sleep(1000L * attempt);
                } catch (InterruptedException ie) {
                    return false;
                }
            }
        }
        if (!cancelled && last != null) {
            STATE.message = "Fail: " + e.relPath + " (" + last.getMessage() + ")";
        }
        return false;
    }

    private void finishChunked(SafTree.Entry e, boolean failed) {
        if (cancelled) return;
        if (failed) {
            synchronized (STATE) {
                STATE.filesFailed++;
            }
            return;
        }
        synchronized (STATE) {
            STATE.filesDone++;
        }
        synchronized (manifest) {
            manifest.put(e.relPath, e.size);
        }
    }

    /** PUT one byte range; the PC writes it at its offset (PC 1.6.0 /chunk). */
    private void uploadRange(SafTree.Entry e, long off, long len) throws Exception {
        String q = URLEncoder.encode(e.relPath, StandardCharsets.UTF_8.name());
        URL u = new URL("http://" + holder.host + ":" + holder.port + "/chunk?path=" + q
                + "&off=" + off + "&total=" + e.size);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(len);
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        android.os.ParcelFileDescriptor pfd = null;
        InputStream in = null;
        try {
            // Positioned read: seek straight to the range (skip() on a SAF
            // stream would read through every earlier byte).
            try {
                pfd = cr.openFileDescriptor(e.docUri, "r");
            } catch (Exception ignore) {
                pfd = null;
            }
            if (pfd != null) {
                java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor());
                fis.getChannel().position(off);
                in = fis;
            } else {
                in = cr.openInputStream(e.docUri);
                if (in == null) throw new Exception("Could not open file: " + e.relPath);
                long skipped = 0;
                while (skipped < off) {
                    long k = in.skip(off - skipped);
                    if (k <= 0) throw new Exception("seek failed");
                    skipped += k;
                }
            }
            long sent = 0;
            try (OutputStream out = c.getOutputStream()) {
                byte[] buf = uploadBuffer.get();
                while (sent < len) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, len - sent));
                    if (n <= 0) throw new Exception("file shorter than expected");
                    out.write(buf, 0, n);
                    sent += n;
                    wireBytes.addAndGet(n);
                }
            }
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignore) { }
            try { if (pfd != null) pfd.close(); } catch (Exception ignore) { }
        }
        int code = c.getResponseCode();
        InputStream rs = code < 400 ? c.getInputStream() : c.getErrorStream();
        if (rs != null) {
            byte[] sink = new byte[4096];
            while (rs.read(sink) > 0) { /* drain: keep-alive reuse */ }
            rs.close();
        }
        if (code != 200) throw new Exception("HTTP " + code);
    }

    private void uploadOnce(SafTree.Entry e) throws Exception {
        String q = URLEncoder.encode(e.relPath, StandardCharsets.UTF_8.name());
        URL u = new URL("http://" + holder.host + ":" + holder.port + "/file?path=" + q);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        try {
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(e.size);
            c.setConnectTimeout(8000);
            c.setReadTimeout(30000);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            InputStream in = cr.openInputStream(e.docUri);
            if (in == null) throw new Exception("Could not open file: " + e.relPath);
            long sent = 0;
            try (OutputStream out = c.getOutputStream()) {
                byte[] buf = uploadBuffer.get();
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    sent += n;
                    wireBytes.addAndGet(n);
                    STATE.currentBytes = sent;
                }
            } finally {
                try { in.close(); } catch (Exception ignore) { }
            }
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            // consume response so the keep-alive connection returns to the pool
            InputStream rs = code < 400 ? c.getInputStream() : c.getErrorStream();
            if (rs != null) {
                byte[] sink = new byte[4096];
                while (rs.read(sink) > 0) { /* drain */ }
                rs.close();
            }
        } finally {
            // No disconnect(): returning the connection to the pool lets the
            // next file reuse it (new TCP+HTTP handshake per file otherwise).
        }
    }

    // ------------------------------------------------------------------
    // Tiny HTTP client helpers
    // ------------------------------------------------------------------

    private JSONObject httpGetJson(String path) {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://" + holder.host + ":" + holder.port + path);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(60000);
            int code = c.getResponseCode();
            if (code != 200) return null;
            InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            in.close();
            return new JSONObject(sb.toString());
        } catch (Exception ex) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private Map<String, Long> fetchManifest() {
        JSONObject m = httpGetJson("/manifest");
        if (m == null || !m.optBoolean("ok")) return null;
        Map<String, Long> out = new HashMap<>();
        JSONObject files = m.optJSONObject("files");
        if (files != null) {
            java.util.Iterator<String> it = files.keys();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, files.optLong(k, -1));
            }
        }
        return out;
    }

    private void httpPostJson(String path, String body) throws Exception {
        URL u = new URL("http://" + holder.host + ":" + holder.port + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(b);
            }
            c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        cancelled = true;
        releaseLocks();
        shutdownPool();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
