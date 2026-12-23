package kg.vmeste.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.net.ssl.*;
import org.json.JSONObject;

/** Зашифрованные сообщения через публичные MQTT-серверы (WebSocket). Музыка здесь не передаётся. */
public class Net {
    public interface Events { void message(JSONObject m, long at); void online(boolean on); }
    public interface Clock { long now(); }
    public static String[] BROKERS = {"wss://broker.hivemq.com:8884/mqtt", "wss://broker.emqx.io:8084/mqtt"};
    static final SecureRandom RND = new SecureRandom();

    final Events events; final Clock clock;
    final List<Link> links = new ArrayList<>();
    final LinkedHashSet<String> seen = new LinkedHashSet<>();
    final ExecutorService sender = Executors.newSingleThreadExecutor();
    volatile SecretKey key; volatile String topic; volatile boolean closed; boolean wasOnline;

    public Net(final String code, Clock c, Events e) {
        clock = c; events = e;
        new Thread("vmeste-key") { public void run() {
            try {
                PBEKeySpec spec = new PBEKeySpec(code.toCharArray(), "ym-together-v2".getBytes(StandardCharsets.UTF_8), 200000, 512);
                byte[] b = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
                StringBuilder t = new StringBuilder("ymt1/");
                for (int i = 32; i < 48; i++) t.append(String.format(Locale.ROOT, "%02x", b[i] & 255));
                topic = t.toString();
                key = new SecretKeySpec(Arrays.copyOf(b, 32), "AES");
                synchronized (links) {
                    if (closed) return;
                    for (String u : BROKERS) { Link l = new Link(u); links.add(l); l.start(); }
                }
            } catch (GeneralSecurityException x) { throw new RuntimeException(x); }
        } }.start();
    }

    public void send(final JSONObject m) {
        if (sender.isShutdown()) return;
        sender.execute(new Runnable() { public void run() {
            if (key == null) return;
            try {
                String u = Long.toString(RND.nextLong(), 36);
                m.put("u", u); fresh(u); // сервер присылает свои же сообщения обратно
                byte[] iv = new byte[12]; RND.nextBytes(iv);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
                byte[] ct = c.doFinal(m.toString().getBytes(StandardCharsets.UTF_8));
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                str(body, topic); body.write(iv); body.write(ct);
                byte[] p = packet(0x30, body.toByteArray());
                List<Link> ls; synchronized (links) { ls = new ArrayList<>(links); }
                for (Link l : ls) if (l.up) l.write(p);
            } catch (Exception ignored) { }
        } });
    }
    public void close() {
        closed = true;
        sender.execute(new Runnable() { public void run() { synchronized (links) { for (Link l : links) l.drop(); } } });
        sender.shutdown();
    }
    boolean fresh(String u) {
        synchronized (seen) {
            if (!seen.add(u)) return false;
            if (seen.size() > 500) { Iterator<String> i = seen.iterator(); i.next(); i.remove(); }
            return true;
        }
    }
    void received(byte[] d, int off) {
        long at = clock.now();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, d, off, 12));
            JSONObject m = new JSONObject(new String(c.doFinal(d, off + 12, d.length - off - 12), StandardCharsets.UTF_8));
            if (!closed && fresh(m.getString("u"))) events.message(m, at);
        } catch (Exception ignored) { /* чужое или битое сообщение */ }
    }
    void status() {
        boolean on = false;
        synchronized (links) {
            for (Link l : links) on |= l.up;
            if (closed || on == wasOnline) return;
            wasOnline = on;
        }
        events.online(on);
    }
    static void str(ByteArrayOutputStream o, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8); o.write(b.length >> 8); o.write(b.length); o.write(b);
    }
    static byte[] packet(int head, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); o.write(head);
        int n = body.length;
        do { int b = n & 127; n >>= 7; o.write(n > 0 ? b | 128 : b); } while (n > 0);
        o.write(body, 0, body.length); return o.toByteArray();
    }

    class Link extends Thread {
        final URI uri; volatile boolean up; volatile Socket sock; OutputStream out;
        Link(String u) { super("vmeste-net"); uri = URI.create(u); setDaemon(true); }

        void drop() { Socket s = sock; if (s != null) try { s.close(); } catch (IOException ignored) { } }

        void frame(int op, byte[] d) throws IOException {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0x80 | op);
            if (d.length < 126) o.write(0x80 | d.length); else { o.write(0x80 | 126); o.write(d.length >> 8); o.write(d.length); }
            byte[] mask = new byte[4]; RND.nextBytes(mask); o.write(mask);
            for (int i = 0; i < d.length; i++) o.write(d[i] ^ mask[i & 3]);
            synchronized (this) { out.write(o.toByteArray()); out.flush(); }
        }
        void write(byte[] p) { try { frame(2, p); } catch (IOException e) { drop(); } }

        public void run() {
            long retry = 1000;
            while (!closed) {
                try { session(); } catch (Exception ignored) { }
                if (up) retry = 1000;
                up = false; drop(); Net.this.status();
                if (closed) return;
                try { sleep(retry); } catch (InterruptedException e) { return; }
                retry = Math.min(retry * 2, 20000);
            }
        }
        void session() throws Exception {
            boolean tls = "wss".equals(uri.getScheme());
            Socket raw = new Socket(); sock = raw;
            raw.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 10000);
            raw.setTcpNoDelay(true); raw.setSoTimeout(20000);
            if (tls) {
                SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, uri.getHost(), uri.getPort(), true);
                sock = s;
                s.startHandshake(); // SSLSocket сам имя сервера не сверяет
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(uri.getHost(), s.getSession())) throw new IOException("host");
            }
            out = sock.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
            byte[] nonce = new byte[16]; RND.nextBytes(nonce);
            StringBuilder k = new StringBuilder(); // base64 без android.util, чтобы код работал и в тестах
            String A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            for (int i = 0; i < 15; i += 3) { int v = (nonce[i] & 255) << 16 | (nonce[i + 1] & 255) << 8 | (nonce[i + 2] & 255);
                for (int j = 18; j >= 0; j -= 6) k.append(A.charAt(v >> j & 63)); }
            int v = nonce[15] & 255; k.append(A.charAt(v >> 2)).append(A.charAt((v & 3) << 4)).append("==");
            out.write(("GET " + uri.getPath() + " HTTP/1.1\r\nHost: " + uri.getHost() + ":" + uri.getPort() + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: "
                + k + "\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: mqtt\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            StringBuilder head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) { head.append((char) in.readUnsignedByte()); if (head.length() > 8192) throw new IOException("head"); }
            if (!head.toString().startsWith("HTTP/1.1 101")) throw new IOException("upgrade");

            ByteArrayOutputStream c = new ByteArrayOutputStream();
            str(c, "MQTT"); c.write(4); c.write(2); c.write(900 >> 8); c.write(900 & 255); // телефон может спать минутами
            str(c, "ymt" + Long.toString(RND.nextLong() & Long.MAX_VALUE, 36));
            frame(2, packet(0x10, c.toByteArray()));

            byte[] buf = new byte[0];
            boolean waiting = false; // отправили ping, ждём ответа
            while (!closed) {
                int b0;
                try { b0 = in.readUnsignedByte(); }
                catch (SocketTimeoutException e) {
                    if (!up || waiting) throw e;
                    waiting = true; frame(2, new byte[]{(byte) 0xC0, 0}); continue;
                }
                int b1 = in.readUnsignedByte();
                long len = b1 & 127;
                if (len == 126) len = in.readUnsignedShort(); else if (len == 127) len = in.readLong();
                if (len < 0 || len > 1 << 20 || (b1 & 128) != 0) throw new IOException("frame");
                byte[] d = new byte[(int) len]; in.readFully(d);
                waiting = false;
                int op = b0 & 15;
                if (op == 8) return;
                if (op == 9) { frame(10, d); continue; }
                if (op > 2) continue;
                byte[] n = Arrays.copyOf(buf, buf.length + d.length); System.arraycopy(d, 0, n, buf.length, d.length);
                buf = parse(n);
            }
        }
        byte[] parse(byte[] b) throws Exception {
            for (;;) {
                int i = 1, len = 0, shift = 0;
                for (;;) { if (i >= b.length) return b; int x = b[i++] & 255; len |= (x & 127) << shift; shift += 7; if (x < 128) break; if (shift > 21) throw new IOException("len"); }
                if (b.length < i + len) return b;
                byte[] body = Arrays.copyOfRange(b, i, i + len);
                int h = b[0] & 255; b = Arrays.copyOfRange(b, i + len, b.length);
                if (h >> 4 == 2) {
                    if (body[1] != 0) throw new IOException("refused");
                    ByteArrayOutputStream s = new ByteArrayOutputStream(); s.write(0); s.write(1); str(s, topic); s.write(0);
                    frame(2, packet(0x82, s.toByteArray()));
                } else if (h >> 4 == 9) { up = true; Net.this.status(); }
                else if (h >> 4 == 3) received(body, 2 + ((body[0] & 255) << 8 | body[1] & 255) + ((h >> 1 & 3) != 0 ? 2 : 0));
            }
        }
    }
}
