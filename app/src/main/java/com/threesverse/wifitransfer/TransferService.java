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
import android.net.NetworkCapabilities;
import android.net.Network;
import android.net.ConnectivityManager;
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
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.security.MessageDigest;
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
    /** v1.8.0: Internet requests are built in memory, so their parts are smaller. */
    private static final int NET_WORKERS = 3;
    private static final long NET_CHUNK = 4L << 20;
    private static final long NET_MIN_FILE = 1L << 20;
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
        public volatile int filesVerified = 0;
        public volatile long wifiPerSec = 0, netPerSec = 0, netBytes = 0;
        /** Why the Internet or WiFi lane is not being used, if it was asked for. */
        public volatile String laneNote = "";
        public final void reset() {
            phase = IDLE; message = ""; currentFile = ""; currentBytes = 0; currentSize = 0;
            filesTotal = 0; filesDone = 0; filesSkipped = 0; filesFailed = 0;
            bytesTotal = 0; bytesDone = 0; bytesPerSec = 0; error = "";
            filesVerified = 0; wifiPerSec = 0; netPerSec = 0; netBytes = 0; laneNote = "";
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
    /** PC 1.8.0+ checks every file against its SHA-256. */
    private volatile boolean pcSha = false;

    private volatile int mode = NetLane.WIFI;
    private NetLane lane;
    /** Set in Both mode, so that WiFi traffic can not move to mobile data. */
    private volatile Network wifiNet;
    /** Bytes given to the Internet lane, retries included. */
    private final AtomicLong netWire = new AtomicLong();
    private long netSampleBytes;
    private double netRate; // last measured speed, kept while the lane is idle

    /** Both lanes take their work from these two queues. */
    private interface Work { void run(boolean net); }
    private final ConcurrentLinkedQueue<Work> smallWork = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Work> bigWork = new ConcurrentLinkedQueue<>();
    /** Hashes files and waits for the PC's check, away from the upload threads. */
    private ExecutorService checkPool;
    /** True from Start until every thread of that transfer has ended. */
    private volatile boolean running = false;
    private volatile int lastStartId;
    /** WiFi connections in use, so Stop does not wait for their timeouts. */
    private final Set<HttpURLConnection> open = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
        String treeUri; String host; int port; String code;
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
        lastStartId = startId;
        if (ACTION_START.equals(action)) {
            startAsForeground("Preparing transfer…");
            if (running) return START_NOT_STICKY; // one transfer at a time
            running = true;
            acquireLocks();
            cr = getContentResolver();
            cancelled = false;
            paused = false;
            holder = new UriHolder();
            holder.treeUri = intent.getStringExtra("treeUri");
            holder.host = intent.getStringExtra("host");
            holder.port = intent.getIntExtra("port", 8765);
            holder.code = intent.getStringExtra("code");
            mode = intent.getIntExtra("mode", NetLane.WIFI);
            intentDirs = intent.getStringArrayExtra("selDirs");
            intentFiles = intent.getStringArrayExtra("selFiles");
            exclDirs = toSet(intent.getStringArrayExtra("exclDirs"));
            exclFiles = toSet(intent.getStringArrayExtra("exclFiles"));
            STATE.reset();
            wireBytes.set(0L);
            netWire.set(0L);
            netRate = 0;
            inFlight.set(0);
            smallWork.clear();
            bigWork.clear();
            // Guard: a broken intent (missing host/port) must never surface as
            // a confusing "Could not reach PC address null:0" network error.
            if (mode != NetLane.NET
                    && (holder.host == null || holder.host.trim().isEmpty() || holder.port <= 0)) {
                STATE.error = "Internal error: PC address was not passed to the transfer. "
                        + "Please fully close the app, reopen it, and press Start Transfer again.";
                STATE.message = "Error: " + STATE.error;
                notify("Transfer error");
                running = false;
                stopForegroundService();
                STATE.phase = State.ERROR;
                return START_NOT_STICKY;
            }
            startManager();
        } else if (!running) {
            stopSelf(startId);
        } else if (ACTION_PAUSE.equals(action) && STATE.phase == State.TRANSFERRING) {
            paused = true;
            STATE.phase = State.PAUSED;
            STATE.message = "Paused - tap Resume to continue.";
            notify("Paused - tap Resume to continue");
        } else if (ACTION_RESUME.equals(action) && STATE.phase == State.PAUSED) {
            paused = false;
            STATE.phase = State.TRANSFERRING;
            STATE.message = "Sending…";
            notify("Resuming transfer…");
        } else if (ACTION_STOP.equals(action)) {
            cancelled = true;
            paused = false;
            STATE.message = "Stopping…";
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
        new Thread(this::runManager, "xfer-manager").start();
    }

    private void runManager() {
        // The end state is shown last: Start works again only when this is all over.
        int end = State.IDLE;
        String endMessage = "Transfer stopped. Press Start again to resume the remaining files.";
        try {
            // Phase 1: hello (PC reachable?)
            STATE.phase = State.SCANNING;
            STATE.message = "Connecting to the PC…";
            JSONObject hello = connect();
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
                end = State.DONE;
                endMessage = "No files found (empty folder).";
                return;
            }

            // Phase 3: manifest - resume support (skip what PC already has)
            Map<String, Long> pc = fetchManifest();
            org.json.JSONArray caps = hello == null ? null : hello.optJSONArray("caps");
            pcChunks = false;
            pcSha = false;
            for (int i = 0; caps != null && i < caps.length(); i++) {
                if ("chunk".equals(caps.optString(i))) pcChunks = true;
                if ("sha256".equals(caps.optString(i))) pcSha = true;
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
            if (cancelled) return;
            STATE.phase = State.TRANSFERRING;
            checkPool = Executors.newFixedThreadPool(2);
            pool = Executors.newFixedThreadPool(WORKERS + NET_WORKERS);
            for (int i = 0; mode != NetLane.NET && i < WORKERS; i++) pool.execute(() -> workLoop(false));
            for (int i = 0; mode != NetLane.WIFI && i < NET_WORKERS; i++) pool.execute(() -> workLoop(true));
            resetSpeedSample();
            dispatchLoop();

            if (!cancelled) {
                end = State.DONE;
                endMessage = "Done! " + STATE.filesDone + " files sent, "
                        + STATE.filesSkipped + " were already on the PC, "
                        + STATE.filesFailed + " failed."
                        + (STATE.filesVerified > 0
                        ? " " + STATE.filesVerified + " checked with SHA-256." : "")
                        + (STATE.netBytes > 0
                        ? " Internet used: " + human(STATE.netBytes) + "." : "");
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
            if (!cancelled) {
                end = State.ERROR;
                STATE.error = e.getMessage() == null ? e.toString() : e.getMessage();
                endMessage = "Error: " + STATE.error;
                notify("Transfer error");
            }
        } finally {
            cancelled = true; // ends the workers
            shutdownPool();
            lane = null;
            running = false;
            stopForegroundService();
            STATE.message = endMessage;
            STATE.phase = end;
        }
    }

    /** Opens the chosen lanes and returns the PC's /hello. One working lane is enough for Both. */
    private JSONObject connect() throws Exception {
        final int wanted = mode;
        wifiNet = null;
        if (wanted == NetLane.WIFI) return httpGetJson("/hello");
        String netError = null;
        JSONObject overNet = null;
        NetLane l = null;
        try {
            if (holder.code == null) throw new Exception("the code from the PC app is missing");
            l = new NetLane(holder.code);
            if (wanted == NetLane.BOTH) l.useMobileData(this);
            NetLane.Reply hi = l.call("GET", "/hello", 0, null, netWire);
            overNet = new JSONObject(new String(hi.body, StandardCharsets.UTF_8));
            if (hi.code != 200) throw new Exception(overNet.optString("error", "HTTP " + hi.code));
        } catch (Exception ex) {
            netError = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            if (l != null) l.close();
            l = null;
        }
        lane = l;
        if (wanted == NetLane.NET) {
            if (netError != null) {
                throw new Exception("Internet transfer did not connect: " + netError
                        + ". Turn on Internet transfer in the PC app and check the code.");
            }
            return overNet;
        }
        mode = NetLane.WIFI; // /hello has to go over WiFi here
        if (netError == null) wifiNet = findWifi();
        JSONObject overWifi = httpGetJson("/hello");
        boolean wifiOk = overWifi != null && overWifi.optBoolean("ok");
        if (netError != null) {
            STATE.laneNote = "WiFi only: " + netError;
            return overWifi;
        }
        if (!wifiOk) {
            STATE.laneNote = "Internet only: the PC was not found on this WiFi";
            mode = NetLane.NET;
            return overNet;
        }
        String here = overWifi.optString("id"), there = overNet.optString("id");
        if (!here.equals(there)) {
            STATE.laneNote = "WiFi only: the code belongs to a different PC";
            lane.close();
            lane = null;
            return overWifi;
        }
        mode = NetLane.BOTH;
        return overWifi;
    }

    private Network findWifi() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
        }
        return null; // the phone may be the hotspot itself
    }

    private void workLoop(boolean net) {
        final boolean both = mode == NetLane.BOTH;
        try {
            while (!cancelled && !Thread.currentThread().isInterrupted()) {
                Work w = null;
                if (!paused) {
                    if (!net || !both) w = smallWork.poll();
                    if (w == null && (!net || !both || netHelps())) w = bigWork.poll();
                }
                if (w == null) Thread.sleep(40);
                else w.run(net);
            }
        } catch (InterruptedException ignore) {
        }
    }

    /** Near the end a slow Internet part would hold up a file WiFi could finish sooner. */
    private boolean netHelps() {
        if (!lane.isUp()) return false;
        double wifi = STATE.wifiPerSec, net = netRate;
        if (wifi <= 0 || net <= 0) return true;
        return (STATE.bytesTotal - STATE.bytesDone) / wifi > NET_CHUNK * NET_WORKERS / net;
    }

    /** A failed part moves to the other lane when there is one. */
    private boolean pickLane(boolean net, int attempt) {
        if (mode != NetLane.BOTH) return mode == NetLane.NET;
        return net ? attempt == 1 : attempt > 2 && lane.isUp();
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
            final long chunk = mode == NetLane.WIFI ? CHUNK : NET_CHUNK;
            if (pcChunks && e.size > (mode == NetLane.WIFI ? CHUNK_MIN_FILE : NET_CHUNK)) {
                // One big file = many parallel streams. A single TCP stream
                // over WiFi stalls on airtime/latency; 8 ranges keep the
                // link full the way download accelerators do.
                final int parts = (int) ((e.size + chunk - 1) / chunk);
                final AtomicInteger left = new AtomicInteger(parts);
                final AtomicLong counted = new AtomicLong();
                final String id = pcSha ? java.util.UUID.randomUUID().toString() : null;
                final FutureTask<byte[]> sum = new FutureTask<>(() -> hashOf(entry));
                final java.util.concurrent.atomic.AtomicBoolean hashing =
                        new java.util.concurrent.atomic.AtomicBoolean(id == null);
                final java.util.concurrent.atomic.AtomicBoolean failed =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                for (int i = 0; i < parts; i++) {
                    final long off = i * chunk;
                    final long len = Math.min(chunk, e.size - off);
                    inFlight.incrementAndGet();
                    bigWork.add(net -> {
                        try {
                            if (cancelled) return;
                            // hash each file as its turn comes, so finished files
                            // are confirmed early and a stop loses little
                            if (hashing.compareAndSet(false, true)) checkPool.execute(sum);
                            if (failed.get()) return;
                            if (!rangeWithRetry(entry, off, len, id, net, counted)) failed.set(true);
                        } finally {
                            if (left.decrementAndGet() == 0) {
                                if (id == null) finishChunked(entry, failed.get());
                                else checkLater(entry, id, sum, counted);
                            }
                            inFlight.decrementAndGet();
                        }
                    });
                }
            } else {
                inFlight.incrementAndGet();
                (e.size >= NET_MIN_FILE ? bigWork : smallWork).add(net -> {
                    try {
                        uploadWithRetry(entry, net);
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
        return wireBytes.get() + netWire.get();
    }

    private void resetSpeedSample() {
        speedSampleAt = SystemClock.elapsedRealtime();
        speedSampleBytes = currentWireBytes();
        smoothedBytesPerSec = 0;
        STATE.bytesPerSec = 0;
        netSampleBytes = netWire.get();
        STATE.wifiPerSec = 0;
        STATE.netPerSec = 0;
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
        long netNow = netWire.get();
        double netInstant = (netNow - netSampleBytes) * 1000.0 / Math.max(1L, dt);
        if (netInstant > 0) netRate = netRate <= 0 ? netInstant : netRate * 0.65 + netInstant * 0.35;
        STATE.netPerSec = netInstant > 0 ? Math.round(netRate) : 0;
        STATE.wifiPerSec = Math.max(0L, STATE.bytesPerSec - STATE.netPerSec);
        STATE.netBytes = netNow;
        netSampleBytes = netNow;
        speedSampleAt = now;
        speedSampleBytes = current;
    }

    private void shutdownPool() {
        if (pool != null) pool.shutdownNow();
        if (checkPool != null) checkPool.shutdownNow();
        for (HttpURLConnection c : open) c.disconnect();
        if (lane != null) lane.close();
        // A worker that outlived this transfer would disturb the next one.
        try {
            if (pool != null) pool.awaitTermination(40, java.util.concurrent.TimeUnit.SECONDS);
            if (checkPool != null) checkPool.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        pool = null;
        checkPool = null;
        open.clear();
    }

    private void stopForegroundService() {
        releaseLocks();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf(lastStartId); // not if a newer command is waiting
    }

    // ------------------------------------------------------------------
    // Upload with retries
    // ------------------------------------------------------------------

    private void uploadWithRetry(SafTree.Entry e, boolean net) {
        Exception last = null;
        for (int attempt = 1; attempt <= RETRIES && !cancelled; attempt++) {
            try {
                uploadOnce(e, pickLane(net, attempt));
                synchronized (STATE) {
                    if (pcSha) STATE.filesVerified++;
                    STATE.filesDone++;
                    STATE.bytesDone += e.size;
                }
                synchronized (manifest) {
                    manifest.put(e.relPath, e.size);
                }
                return;
            } catch (Exception ex) {
                last = ex;
                if (mode == NetLane.BOTH) wifiNet = findWifi(); // it changes on reconnect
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

    /** counted: bytes of this file already in STATE.bytesDone; null when a part is sent again. */
    private boolean rangeWithRetry(SafTree.Entry e, long off, long len, String id,
                                   boolean net, AtomicLong counted) {
        Exception last = null;
        for (int attempt = 1; attempt <= RETRIES + 1 && !cancelled; attempt++) {
            try {
                uploadRange(e, off, len, id, pickLane(net, attempt));
                if (counted != null) {
                    counted.addAndGet(len);
                    synchronized (STATE) {
                        STATE.bytesDone += len;
                    }
                }
                return true;
            } catch (Exception ex) {
                last = ex;
                if (mode == NetLane.BOTH) wifiNet = findWifi();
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

    // ------------------------------------------------------------------
    // v1.8.0: the PC compares the finished file with this phone's SHA-256
    // ------------------------------------------------------------------

    private byte[] hashOf(SafTree.Entry e) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = openAt(e, 0)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) throw new Exception("stopped");
                md.update(buf, 0, n);
            }
        }
        return md.digest();
    }

    private void checkLater(SafTree.Entry e, String id, Future<byte[]> sum, AtomicLong counted) {
        ExecutorService p = checkPool;
        if (cancelled || p == null) return;
        inFlight.incrementAndGet();
        try {
            p.execute(() -> {
                try {
                    check(e, id, sum, counted);
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            inFlight.decrementAndGet();
        }
    }

    /** Asks the PC to check the file, sending lost or damaged parts again. */
    private void check(SafTree.Entry e, String id, Future<byte[]> first, AtomicLong counted) {
        String why = "SHA-256 still different after sending it again";
        try {
            byte[] sum = first.get();
            int rounds = 0, noAnswer = 0;
            while (rounds < 4 && !cancelled) {
                JSONObject r = control("POST", "/finish?path="
                        + URLEncoder.encode(e.relPath, StandardCharsets.UTF_8.name())
                        + "&total=" + e.size + "&u=" + id + "&sha256=" + NetLane.hex(sum), null);
                String state = r == null ? "" : r.optString("state");
                if ("ok".equals(state)) {
                    synchronized (STATE) {
                        STATE.filesDone++;
                        STATE.filesVerified++;
                        STATE.bytesDone += e.size - counted.get();
                    }
                    synchronized (manifest) {
                        manifest.put(e.relPath, e.size);
                    }
                    return;
                }
                if ("hashing".equals(state)) {
                    Thread.sleep(300);
                } else if ("missing".equals(state)) {
                    rounds++;
                    org.json.JSONArray gaps = r.optJSONArray("ranges");
                    for (int i = 0; gaps != null && i < gaps.length(); i++) {
                        JSONObject g = gaps.getJSONObject(i);
                        sendAgain(e, id, g.getLong("Off"), g.getLong("Len"));
                    }
                } else if ("mismatch".equals(state)) {
                    rounds++;
                    sum = hashOf(e); // the file may have changed on the phone
                    sendAgain(e, id, 0, e.size);
                } else if (++noAnswer >= 4) {
                    throw new Exception(r == null ? "no answer from the PC"
                            : r.optString("error", "the PC could not check it"));
                } else {
                    Thread.sleep(1500);
                }
            }
        } catch (InterruptedException ie) {
            return;
        } catch (Exception ex) {
            Throwable t = ex.getCause() == null ? ex : ex.getCause();
            why = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        if (cancelled) return;
        synchronized (STATE) {
            STATE.filesFailed++;
            STATE.message = "Fail: " + e.relPath + " (" + why + ")";
        }
    }

    private void sendAgain(SafTree.Entry e, String id, long from, long len) throws Exception {
        long step = mode == NetLane.WIFI ? CHUNK : NET_CHUNK;
        for (long off = from; off < from + len; off += step) {
            if (!rangeWithRetry(e, off, Math.min(step, from + len - off), id, false, null)) {
                throw new Exception("connection lost");
            }
        }
    }

    /** Positioned read: seek straight to the range (skip() on a SAF stream
     * would read through every earlier byte). */
    private InputStream openAt(SafTree.Entry e, long off) throws Exception {
        android.os.ParcelFileDescriptor pfd = null;
        try {
            pfd = cr.openFileDescriptor(e.docUri, "r");
        } catch (Exception ignore) {
        }
        InputStream in = null;
        try {
            if (pfd != null) {
                java.io.FileInputStream fis = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
                in = fis;
                if (off > 0) fis.getChannel().position(off);
                return in;
            }
            in = cr.openInputStream(e.docUri);
            if (in == null) throw new Exception("Could not open file: " + e.relPath);
            long skipped = 0;
            while (skipped < off) {
                long k = in.skip(off - skipped);
                if (k <= 0) throw new Exception("seek failed");
                skipped += k;
            }
            return in;
        } catch (Exception ex) {
            if (in != null) in.close();
            throw ex;
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws Exception {
        while (len > 0) {
            int n = in.read(buf, off, len);
            if (n <= 0) throw new Exception("file shorter than expected");
            off += n;
            len -= n;
        }
    }

    /** Without this, a wrong size from the storage provider would send a cut file. */
    private static void expectEnd(InputStream in) throws Exception {
        if (in.read() != -1) throw new Exception("file is larger than listed, open the folder again");
    }

    private HttpURLConnection wifiPut(String target, long len) throws Exception {
        HttpURLConnection c = wifi(target);
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(len);
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        return c;
    }

    /** Reads the whole answer, so the keep-alive connection can be reused. */
    private static void expectOk(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        NetLane.readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
        if (code != 200) throw new Exception("HTTP " + code);
    }

    /** PUT one byte range; the PC writes it at its offset (PC 1.6.0 /chunk). */
    private void uploadRange(SafTree.Entry e, long off, long len, String id, boolean net) throws Exception {
        String target = "/chunk?path=" + URLEncoder.encode(e.relPath, StandardCharsets.UTF_8.name())
                + "&off=" + off + "&total=" + e.size + (id == null ? "" : "&u=" + id);
        try (InputStream in = openAt(e, off)) {
            if (net) {
                NetLane.Reply r = lane.call("PUT", target, (int) len,
                        (buf, at) -> readFully(in, buf, at, (int) len), netWire);
                if (r.code != 200) throw new Exception("HTTP " + r.code);
                return;
            }
            HttpURLConnection c = wifiPut(target, len);
            open.add(c);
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
            expectOk(c);
            open.remove(c);
        }
    }

    /** A small file in one request; with PC 1.8.0+ its SHA-256 follows the last byte. */
    private void uploadOnce(SafTree.Entry e, boolean net) throws Exception {
        String target = "/file?path=" + URLEncoder.encode(e.relPath, StandardCharsets.UTF_8.name())
                + (pcSha ? "&sha=tail" : "");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = openAt(e, 0)) {
            if (net) {
                final int size = (int) e.size;
                NetLane.Reply r = lane.call("PUT", target, size + (pcSha ? 32 : 0), (buf, at) -> {
                    readFully(in, buf, at, size);
                    expectEnd(in);
                    if (pcSha) {
                        md.update(buf, at, size);
                        md.digest(buf, at + size, 32);
                    }
                }, netWire);
                if (r.code != 200) throw new Exception("HTTP " + r.code);
                return;
            }
            HttpURLConnection c = wifiPut(target, e.size + (pcSha ? 32 : 0));
            open.add(c);
            long sent = 0;
            try (OutputStream out = c.getOutputStream()) {
                byte[] buf = uploadBuffer.get();
                int n;
                while (sent < e.size && (n = in.read(buf, 0, (int) Math.min(buf.length, e.size - sent))) > 0) {
                    out.write(buf, 0, n);
                    if (pcSha) md.update(buf, 0, n);
                    sent += n;
                    wireBytes.addAndGet(n);
                    STATE.currentBytes = sent;
                }
                if (sent != e.size) throw new Exception("file shorter than expected");
                expectEnd(in);
                if (pcSha) out.write(md.digest());
            }
            expectOk(c);
            open.remove(c);
        }
    }

    // ------------------------------------------------------------------
    // Tiny HTTP client helpers
    // ------------------------------------------------------------------

    private HttpURLConnection wifi(String target) throws Exception {
        URL u = new URL("http://" + holder.host + ":" + holder.port + target);
        return (HttpURLConnection) (wifiNet != null ? wifiNet.openConnection(u) : u.openConnection());
    }

    /** Small JSON request to the PC over the main lane; null when it did not answer. */
    private JSONObject control(String method, String target, String json) {
        byte[] b = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = null;
        try {
            byte[] answer;
            if (mode == NetLane.NET) {
                answer = lane.call(method, target, b.length,
                        (buf, at) -> System.arraycopy(b, 0, buf, at, b.length), netWire).body;
            } else {
                c = wifi(target);
                c.setConnectTimeout(6000);
                c.setReadTimeout(60000);
                c.setRequestMethod(method);
                if ("POST".equals(method)) {
                    c.setDoOutput(true);
                    c.setFixedLengthStreamingMode(b.length);
                    c.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(b);
                    }
                }
                int code = c.getResponseCode();
                answer = NetLane.readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
            }
            return new JSONObject(new String(answer, StandardCharsets.UTF_8));
        } catch (Exception ex) {
            if (mode != NetLane.BOTH || cancelled) return null;
            // WiFi dropped: ask over the Internet lane instead
            wifiNet = findWifi();
            try {
                return new JSONObject(new String(lane.call(method, target, b.length,
                        (buf, at) -> System.arraycopy(b, 0, buf, at, b.length), netWire).body, StandardCharsets.UTF_8));
            } catch (Exception alsoDown) {
                return null;
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private JSONObject httpGetJson(String path) {
        return control("GET", path, null);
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

    private void httpPostJson(String path, String body) {
        control("POST", path, body);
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
