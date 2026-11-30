package cc.winboll.studio.winboll.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import cc.winboll.studio.winboll.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Intranet DNS module: resolves *.studio.winboll with the configured intranet DNS
 * (primary) and falls back to a public DNS (secondary).
 *
 * Both server fields are empty by default: when the user leaves them blank the module
 * uses the DNS of the current network (the system resolver), which is the normal case
 * for a device that already joined the LAN. The settings page can also set an explicit
 * primary / secondary server; values are kept in device preferences.
 *
 * Build-time defaults may still be injected from winboll.properties
 * (IntranetDNSPrimary / IntranetDNSSecondary), but they are optional and empty unless
 * the local properties file sets them, so no IP literal is kept in the tracked source.
 *
 * Authentication rule: an intranet host name answered by a configured intranet DNS is
 * reported as trusted; answers from a public resolver are reported as untrusted, because
 * a public resolver cannot legitimately own those names. Answers returned by the
 * network's own DNS are labelled as such and are not judged.
 *
 * Note: Android does not allow an app to change the system resolver. This module is
 * the app-side resolver used by diagnostics and by future API calls; WebView still
 * follows the system DNS.
 *
 * @Author ZhanGSKen&豆包&Big Pickle&MiMo
 * @Date 2026/11/28
 */
public class IntranetDns {

    public static final String TAG = "IntranetDns";

    public static final String PREFS_NAME = "winboll_intranet_dns";
    public static final String KEY_PRIMARY = "dns_primary";
    public static final String KEY_SECONDARY = "dns_secondary";

    /** Optional intranet DNS server injected from winboll.properties (empty by default). */
    public static final String DEFAULT_PRIMARY = BuildConfig.INTRANET_DNS_PRIMARY;
    /** Optional secondary DNS fallback injected from winboll.properties (empty by default). */
    public static final String DEFAULT_SECONDARY = BuildConfig.INTRANET_DNS_SECONDARY;

    /** Domain suffix served by the intranet DNS. */
    public static final String INTRANET_SUFFIX = ".studio.winboll";

    private static final int DNS_PORT = 53;
    private static final int UDP_TIMEOUT_MS = 1500;
    private static final int TCP_TIMEOUT_MS = 3000;
    private static final int TYPE_A = 1;
    private static final int CLASS_IN = 1;

    /** Result of one resolution attempt. */
    public static final class Result {
        public String server;
        public List<String> addresses = new ArrayList<String>();
        public long elapsedMs;
        public String error;
        public boolean trusted;
        /** True when the answer came from the DNS of the current network (system resolver). */
        public boolean networkDns;

        public boolean isOk() {
            return error == null && addresses.size() > 0;
        }

        public String toDisplayString(String host) {
            StringBuilder sb = new StringBuilder();
            sb.append(host).append(" -> ");
            if (isOk()) {
                for (int i = 0; i < addresses.size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(addresses.get(i));
                }
            } else {
                sb.append("解析失败");
                if (error != null) {
                    sb.append(" (").append(error).append(")");
                }
            }
            sb.append("\nDNS: ").append(server).append(" · ").append(elapsedMs).append(" ms");
            if (networkDns) {
                sb.append(" · 系统解析");
            } else {
                sb.append(" · ").append(trusted ? "内网应答（可信）" : "非内网应答（不可信）");
            }
            return sb.toString();
        }
    }

    /**
     * Primary DNS: device preference first, then the optional build-time default.
     * Empty by default, which means "use the DNS of the current network".
     */
    public static String getPrimary(Context context) {
        String value = getPrefs(context).getString(KEY_PRIMARY, null);
        if (TextUtils.isEmpty(value) || value.trim().length() == 0) {
            return DEFAULT_PRIMARY;
        }
        return value.trim();
    }

    /** Secondary DNS: same resolution order as {@link #getPrimary(Context)}. */
    public static String getSecondary(Context context) {
        String value = getPrefs(context).getString(KEY_SECONDARY, null);
        if (TextUtils.isEmpty(value) || value.trim().length() == 0) {
            return DEFAULT_SECONDARY;
        }
        return value.trim();
    }

    public static void saveServers(Context context, String primary, String secondary) {
        getPrefs(context).edit()
                .putString(KEY_PRIMARY, primary)
                .putString(KEY_SECONDARY, secondary)
                .apply();
    }

    private static SharedPreferences getPrefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** True when the host name belongs to the intranet suffix. */
    public static boolean isIntranetHost(String host) {
        return host != null && host.toLowerCase(Locale.US).endsWith(INTRANET_SUFFIX);
    }

    /**
     * Resolve the host with the intranet DNS first, then the secondary DNS.
     * When neither is configured (the default), or when both fail, the DNS of the
     * current network (system resolver) is used.
     * Never throws; errors are reported inside the result.
     */
    public static Result resolve(Context context, String host) {
        String primary = getPrimary(context);
        String secondary = getSecondary(context);

        if (TextUtils.isEmpty(primary) && TextUtils.isEmpty(secondary)) {
            return resolveByNetwork(host);
        }

        Result reported = null;
        if (!TextUtils.isEmpty(primary)) {
            Result first = queryOnce(primary, host);
            first.trusted = isIntranetHost(host) && isIntranetServer(primary);
            if (first.isOk()) {
                return first;
            }
            reported = first;
        }

        if (!TextUtils.isEmpty(secondary) && !secondary.equalsIgnoreCase(primary)) {
            Result second = queryOnce(secondary, host);
            second.trusted = isIntranetHost(host) && isIntranetServer(secondary);
            if (second.isOk()) {
                return second;
            }
            if (reported == null) {
                reported = second;
            }
        }

        // Last resort: let the current network resolve the name.
        Result network = resolveByNetwork(host);
        if (network.isOk()) {
            return network;
        }
        if (reported == null) {
            reported = network;
        }
        reported.error = reported.error == null ? "no answer" : reported.error;
        return reported;
    }

    /** Resolve with the DNS of the current network (the system resolver). */
    private static Result resolveByNetwork(String host) {
        Result result = new Result();
        result.server = "当前网络 DNS";
        result.networkDns = true;
        long started = System.currentTimeMillis();
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            if (all != null) {
                for (int i = 0; i < all.length; i++) {
                    String ip = all[i].getHostAddress();
                    if (ip != null && !result.addresses.contains(ip)) {
                        result.addresses.add(ip);
                    }
                }
            }
            if (result.addresses.isEmpty()) {
                result.error = "no A record";
            }
        } catch (Exception e) {
            result.error = e.getClass().getSimpleName();
        } finally {
            result.elapsedMs = System.currentTimeMillis() - started;
        }
        return result;
    }

    private static boolean isIntranetServer(String server) {
        if (server == null) {
            return false;
        }
        String[] parts = server.trim().split("\\.");
        if (parts.length != 4) {
            return false;
        }
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            if (a == 10) {
                return true;
            }
            if (a == 172 && b >= 16 && b <= 31) {
                return true;
            }
            return a == 192 && b == 168;
        } catch (Exception e) {
            return false;
        }
    }

    private static Result queryOnce(String server, String host) {
        Result result = new Result();
        result.server = server;
        long started = System.currentTimeMillis();
        try {
            byte[] query = buildQuery(host);
            // UDP first (cheap); some firewalls drop UDP/53, so fall back to TCP/53.
            Result udp = queryUdp(server, host, query);
            if (udp.isOk()) {
                result.addresses = udp.addresses;
            } else {
                Result tcp = queryTcp(server, host, query);
                if (tcp.isOk()) {
                    result.addresses = tcp.addresses;
                } else {
                    result.error = tcp.error != null ? tcp.error : udp.error;
                }
            }
        } catch (Exception e) {
            result.error = e.getClass().getSimpleName();
        } finally {
            result.elapsedMs = System.currentTimeMillis() - started;
        }
        return result;
    }

    private static Result queryUdp(String server, String host, byte[] query) {
        Result result = new Result();
        result.server = server;
        DatagramSocket socket = null;
        try {
            InetAddress address = InetAddress.getByName(server.trim());
            socket = new DatagramSocket();
            socket.setSoTimeout(UDP_TIMEOUT_MS);
            DatagramPacket out = new DatagramPacket(query, query.length, address, DNS_PORT);
            socket.send(out);

            byte[] buffer = new byte[512];
            DatagramPacket in = new DatagramPacket(buffer, buffer.length);
            socket.receive(in);
            result.addresses = parseAnswers(buffer, in.getLength());
            if (result.addresses.isEmpty()) {
                result.error = "no A record";
            }
        } catch (Exception e) {
            result.error = e.getClass().getSimpleName();
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        return result;
    }

    private static Result queryTcp(String server, String host, byte[] query) {
        Result result = new Result();
        result.server = server;
        Socket socket = null;
        try {
            InetAddress address = InetAddress.getByName(server.trim());
            socket = new Socket();
            socket.connect(new InetSocketAddress(address, DNS_PORT), TCP_TIMEOUT_MS);
            socket.setSoTimeout(TCP_TIMEOUT_MS);

            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = in.readUnsignedShort();
            byte[] response = new byte[length];
            in.readFully(response);
            result.addresses = parseAnswers(response, length);
            if (result.addresses.isEmpty()) {
                result.error = "no A record";
            }
        } catch (Exception e) {
            result.error = e.getClass().getSimpleName();
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        return result;
    }

    private static byte[] buildQuery(String host) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        // Header: id=0x5742, flags=RD, qdcount=1, ancount=0, nscount=0, arcount=0
        bos.write(new byte[]{0x57, 0x42, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});
        String[] labels = host.toLowerCase(Locale.US).split("\\.");
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (label.length() == 0) {
                continue;
            }
            bos.write(label.length());
            bos.write(label.getBytes("US-ASCII"));
        }
        bos.write(0x00);
        bos.write(new byte[]{(byte) TYPE_A, 0x00, (byte) CLASS_IN, 0x00});
        return bos.toByteArray();
    }

    private static List<String> parseAnswers(byte[] data, int length) {
        List<String> list = new ArrayList<String>();
        try {
            int qdCount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
            int anCount = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
            int offset = 12;
            for (int i = 0; i < qdCount; i++) {
                offset = skipName(data, offset);
                offset += 4; // qtype + qclass
            }
            for (int i = 0; i < anCount; i++) {
                offset = skipName(data, offset);
                if (offset + 10 > length) {
                    break;
                }
                int type = ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
                int rdLength = ((data[offset + 8] & 0xFF) << 8) | (data[offset + 9] & 0xFF);
                offset += 10;
                if (type == TYPE_A && rdLength == 4 && offset + 4 <= length) {
                    String ip = (data[offset] & 0xFF) + "."
                            + (data[offset + 1] & 0xFF) + "."
                            + (data[offset + 2] & 0xFF) + "."
                            + (data[offset + 3] & 0xFF);
                    if (!list.contains(ip)) {
                        list.add(ip);
                    }
                }
                offset += rdLength;
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private static int skipName(byte[] data, int offset) {
        int guard = 0;
        while (offset < data.length && guard < 256) {
            int len = data[offset] & 0xFF;
            if (len == 0) {
                return offset + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                return offset + 2;
            }
            offset += 1 + len;
            guard++;
        }
        return offset;
    }

    /** Format helper used by the settings page. */
    public static String describeServers(Context context) {
        String primary = getPrimary(context);
        String secondary = getSecondary(context);
        if (TextUtils.isEmpty(primary) && TextUtils.isEmpty(secondary)) {
            return "当前网络 DNS";
        }
        if (TextUtils.isEmpty(secondary)) {
            return primary;
        }
        return primary + " / " + secondary;
    }
}



