package com.threesverse.wifitransfer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * v1.8.0: the optional Internet lane. Requests go to the PC through a relay
 * that only sees AES-256-GCM boxes; the key comes from the 16-character code
 * on the PC. Message format: pc/relay.go.
 */
final class NetLane {
    static final int WIFI = 0, NET = 1, BOTH = 2;
    static String relay = "https://3sverse-transfer-relay.abaduchanna.workers.dev";

    interface Body {
        void fill(byte[] buf, int off) throws Exception;
    }

    static final class Reply {
        final int code;
        final byte[] body;

        Reply(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }
    }

    private final String room;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network cellular;
    private volatile boolean up = true;
    private final java.util.Set<HttpURLConnection> open = java.util.concurrent.ConcurrentHashMap.newKeySet();

    NetLane(String code) throws Exception {
        room = hex(sha256("3sverse-room:" + code));
        key = new SecretKeySpec(sha256("3sverse-key:" + code), "AES");
    }

    /** Capital letters and digits only; null when it is not a full code. */
    static String cleanCode(String typed) {
        String c = typed == null ? "" : typed.toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
        return c.length() == 16 ? c : null;
    }

    /** Next to WiFi this lane needs mobile data; Android keeps WiFi for the rest. */
    void useMobileData(Context ctx) throws Exception {
        cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        final CountDownLatch answered = new CountDownLatch(1);
        callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                cellular = n;
                up = true;
                answered.countDown();
            }

            @Override
            public void onLost(Network n) {
                if (n.equals(cellular)) up = false;
            }

            @Override
            public void onUnavailable() {
                answered.countDown();
            }
        };
        cm.requestNetwork(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback, 10000);
        answered.await(11, TimeUnit.SECONDS);
        if (cellular == null) throw new Exception("mobile data is off or has no signal");
    }

    boolean isUp() {
        return up;
    }

    void close() {
        up = false;
        for (HttpURLConnection c : open) c.disconnect();
        if (callback != null) {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Exception ignore) {
            }
            callback = null;
        }
    }

    Reply call(String method, String target, int len, Body body, AtomicLong sent) throws Exception {
        try {
            return send(method, target, len, body, sent);
        } catch (OutOfMemoryError e) {
            throw new Exception("not enough memory on the phone");
        }
    }

    private Reply send(String method, String target, int len, Body body, AtomicLong sent) throws Exception {
        byte[] head = new JSONObject().put("m", method).put("p", target)
                .put("t", System.currentTimeMillis()).toString().getBytes(StandardCharsets.UTF_8);
        byte[] plain = new byte[4 + head.length + len];
        ByteBuffer.wrap(plain).putInt(head.length).put(head);
        if (len > 0) body.fill(plain, 4 + head.length);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        byte[] box = new byte[12 + aes.getOutputSize(plain.length)];
        System.arraycopy(nonce, 0, box, 0, 12);
        int size = 12 + aes.doFinal(plain, 0, plain.length, box, 12);
        plain = null;

        URL u = new URL(relay + "/v1/" + room + "/rpc");
        Network n = cellular;
        HttpURLConnection c = (HttpURLConnection) (n != null ? n.openConnection(u) : u.openConnection());
        open.add(c);
        try {
            return exchange(c, box, size, aes, sent);
        } finally {
            open.remove(c);
        }
    }

    private Reply exchange(HttpURLConnection c, byte[] box, int size, Cipher aes, AtomicLong sent) throws Exception {
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(size);
        c.setConnectTimeout(15000);
        c.setReadTimeout(120000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        try (OutputStream out = c.getOutputStream()) {
            for (int off = 0; off < size; off += 65536) {
                int k = Math.min(65536, size - off);
                out.write(box, off, k);
                if (sent != null) sent.addAndGet(k);
            }
        }
        int code = c.getResponseCode();
        byte[] answer = readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
        if (code != 200) {
            throw new Exception(code == 503 ? "the PC is not online, or the code is wrong"
                    : code == 429 ? "today's Internet limit is used up" : "relay error " + code);
        }
        if (answer.length < 30) throw new Exception("bad relay answer");
        aes.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, answer, 0, 12));
        byte[] text = aes.doFinal(answer, 12, answer.length - 12);
        return new Reply(((text[0] & 255) << 8) | (text[1] & 255),
                java.util.Arrays.copyOfRange(text, 2, text.length));
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in == null) return out.toByteArray();
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            in.close();
        }
        return out.toByteArray();
    }

    private static byte[] sha256(String s) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 255));
        return sb.toString();
    }
}
