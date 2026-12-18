package ro.eldude.remotescreen;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Legătura telefonului tău cu Note 8: alege adresa (acasă sau Tailscale), se prezintă
 * (versiune + cod de împerechere) și dă înapoi socket-ul gata de folosit.
 * Folosită de ecranul de control și de notificarea cu muzica.
 */
final class Link {

    /** Ce nu merge, spus pe înțeles; [retry] = are rost să încercăm din nou singuri. */
    static final class Failure extends IOException {
        final boolean retry;
        final boolean needCode;
        Failure(String msg, boolean retry, boolean needCode) {
            super(msg);
            this.retry = retry;
            this.needCode = needCode;
        }
    }

    final Socket socket;
    final DataInputStream in;
    final DataOutputStream out;
    final String address;
    final boolean viaTailscale;
    final String hostVersion;

    private Link(Socket s, DataInputStream in, DataOutputStream out, String addr, String hostVersion) {
        this.socket = s;
        this.in = in;
        this.out = out;
        this.address = addr;
        this.viaTailscale = isTailscale(addr);
        this.hostVersion = hostVersion;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("client", Context.MODE_PRIVATE);
    }

    static boolean isTailscale(String ip) {
        // Tailscale dă adrese din 100.64.0.0/10
        if (ip == null || !ip.startsWith("100.")) return false;
        try {
            int b = Integer.parseInt(ip.split("\\.")[1]);
            return b >= 64 && b <= 127;
        } catch (Exception e) {
            return false;
        }
    }

    /** Ești pe un Wi-Fi (chiar dacă Tailscale e pornit)? */
    static boolean onWifi(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Prioritatea de trimis: „Răspuns” dacă e aleasă, sau automat pe date mobile. */
    static boolean responseMode(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean("prio_response", false)) return true;
        return p.getBoolean("prio_auto_mobile", true) && !onWifi(c);
    }

    /** Adresele de încercat, în ordine: acasă întâi dacă ești pe Wi-Fi, altfel Tailscale întâi. */
    static List<String> candidates(Context c, boolean homeFirst) {
        SharedPreferences p = prefs(c);
        String local = p.getString("host", null);
        String ts = p.getString("ts_host", null);
        List<String> l = new ArrayList<>();
        if (homeFirst) { add(l, local); add(l, ts); } else { add(l, ts); add(l, local); }
        return l;
    }

    private static void add(List<String> l, String s) {
        if (s != null && !s.trim().isEmpty() && !l.contains(s.trim())) l.add(s.trim());
    }

    /**
     * Se conectează și se prezintă. [mode] = "H hevc,avc" (video) sau "O" (doar muzica).
     * Aruncă Failure cu mesajul de arătat.
     */
    static Link open(Context c, boolean homeFirst, String mode, boolean response) throws Failure {
        List<String> addrs = candidates(c, homeFirst);
        if (addrs.isEmpty()) throw new Failure("Nu știu adresa lui Note 8 încă.", true, false);
        Failure last = null;
        for (String a : addrs) {
            try {
                return openOne(c, a, mode, response);
            } catch (Failure f) {
                if (!f.retry) throw f;           // cod / versiune: n-are rost altă adresă
                last = f;
            }
        }
        throw last;
    }

    private static Link openOne(Context c, String addr, String mode, boolean response) throws Failure {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(addr, Proto.TCP_PORT), isTailscale(addr) ? 5000 : 2500);
            s.setTcpNoDelay(true);
            int wait = isTailscale(addr) ? 6000 : 3000;
            s.setSoTimeout(wait);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            out.writeUTF("V " + Proto.VERSION + " " + BuildInfo.version(c));
            out.flush();

            // așteptăm prezentarea lui Note 8 (o versiune veche n-o trimite deloc)
            byte[] hello = null;
            long until = System.currentTimeMillis() + wait;
            while (hello == null) {
                if (System.currentTimeMillis() > until) throw new SocketTimeoutException();
                int len = in.readInt();
                if (len == 0) continue;
                if (len < 1 || len > 1 << 20) throw new IOException("pachet ciudat");
                byte type = in.readByte();
                byte[] b = new byte[len - 1];
                in.readFully(b);
                if (type == Proto.T_HELLO) hello = b;
                else if (type == Proto.T_REJECT) throw rejected(b);
            }
            DataInputStream h = new DataInputStream(new ByteArrayInputStream(hello));
            int proto = h.readInt();
            boolean needCode = h.readByte() == 1;
            byte[] nonce = new byte[16];
            h.readFully(nonce);
            String tsIp = h.readUTF();
            String hostVer = h.readUTF();

            if (proto != Proto.VERSION) {
                String mine = BuildInfo.version(c);
                throw new Failure(proto < Proto.VERSION
                        ? "Note 8 are o versiune mai veche (" + hostVer + "), telefonul ăsta are " + mine
                          + ".\n\nInstalează același APK și pe Note 8."
                        : "Note 8 are o versiune mai nouă (" + hostVer + "), telefonul ăsta are " + mine
                          + ".\n\nInstalează același APK și pe telefonul ăsta.", false, false);
            }
            // Note 8 ne spune adresa lui Tailscale: o ținem minte pentru când ești plecat de acasă
            if (isTailscale(tsIp) && !tsIp.equals(prefs(c).getString("ts_host", null))) {
                prefs(c).edit().putString("ts_host", tsIp).apply();
                ClientLog.add(c, "Am aflat adresa Tailscale a lui Note 8: " + tsIp);
            }
            if (needCode) {
                String code = prefs(c).getString("pair_code", "");
                if (code.isEmpty()) throw new Failure("Note 8 cere codul de împerechere.", false, true);
                out.writeUTF("W " + hmac(code, nonce));
            }
            out.writeUTF("Q " + (response ? 1 : 0));
            out.writeUTF(mode);
            out.flush();
            s.setSoTimeout(Proto.TIMEOUT_MS);
            if (!isTailscale(addr) && !addr.equals(prefs(c).getString("host", null))) {
                prefs(c).edit().putString("host", addr).apply();
            }
            return new Link(s, in, out, addr, hostVer);
        } catch (Failure f) {
            close(s);
            throw f;
        } catch (SocketTimeoutException e) {
            close(s);
            // s-a conectat, dar nu s-a prezentat: aplicație veche pe Note 8
            if (s.isConnected()) throw new Failure("Note 8 are o versiune mai veche a aplicației (0.3 sau mai veche)."
                    + "\n\nInstalează același APK și pe Note 8.", false, false);
            throw new Failure("Nu ajung la " + addr, true, false);
        } catch (Exception e) {
            close(s);
            throw new Failure("Nu ajung la " + addr, true, false);
        }
    }

    static Failure rejected(byte[] b) {
        try {
            DataInputStream d = new DataInputStream(new ByteArrayInputStream(b));
            byte why = d.readByte();
            String msg = d.readUTF();
            return new Failure(msg, false, why == Proto.REJECT_CODE_WRONG || why == Proto.REJECT_CODE_NEEDED);
        } catch (Exception e) {
            return new Failure("Note 8 a refuzat legătura.", false, false);
        }
    }

    static String hmac(String code, byte[] nonce) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(code.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] r = m.doFinal(nonce);
            StringBuilder sb = new StringBuilder();
            for (byte x : r) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    void send(String cmd) {
        try {
            synchronized (out) {
                out.writeUTF(cmd);
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    void close() { close(socket); }

    private static void close(Socket s) {
        try { s.close(); } catch (Exception ignored) {}
    }
}
