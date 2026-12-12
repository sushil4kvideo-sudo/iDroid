// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Process;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bridges Android's active network state, routes, and DNS resolver into iOS:
 * 1) Publishes IPv4 addresses/routes (including stacked 464XLAT cellular links) to network-v4 and
 *    active DNS servers to dns-v4.
 * 2) Runs an abstract-socket DNS bridge queried by ikernel's net.idroid.resolve4 so lookups work
 *    across Wi-Fi, cellular, Private DNS, and VPNs without SELinux blocks on /dev/socket/dnsproxyd.
 */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static final String TAG = "iDroidNet";
    private static NetworkLink current;
    private static DnsBridge dnsBridge;

    private final ConnectivityManager cm;
    private final File file;
    private final File dnsFile;
    private Network active;
    private volatile List<InetAddress> activeDns = new ArrayList<>();

    private NetworkLink(ConnectivityManager cm, File home) {
        this.cm = cm;
        this.file = new File(home, "network-v4");
        this.dnsFile = new File(home, "dns-v4");
    }

    static synchronized void start(Context context, File home) {
        if (dnsBridge == null) {
            dnsBridge = new DnsBridge();
            dnsBridge.start();
        }
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        if (current != null && current.file.getParentFile().equals(home)) {
            current.refreshNow();
            return;
        }
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(cm, home);
            current.refreshNow();
            cm.registerDefaultNetworkCallback(current);
        } catch (RuntimeException e) {
            current = null;
            Log.w(TAG, "Default network unavailable", e);
        }
    }

    private void refreshNow() {
        Network net = cm.getActiveNetwork();
        active = net;
        write(net == null ? null : cm.getLinkProperties(net));
    }

    @Override
    public void onAvailable(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            try {
                write(cm.getLinkProperties(network));
            } catch (RuntimeException ignored) { }
        }
    }

    @Override
    public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            if (active == null || active.equals(network)) {
                active = network;
                try {
                    write(cm.getLinkProperties(network));
                } catch (RuntimeException ignored) { }
            }
        }
    }

    @Override
    public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(properties);
        }
    }

    @Override
    public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            Network fallback = cm.getActiveNetwork();
            if (fallback != null && !fallback.equals(network)) {
                active = fallback;
                write(cm.getLinkProperties(fallback));
            } else {
                active = null;
                write(null);
            }
        }
    }

    private static synchronized Network activeNetwork() {
        return current != null ? current.active : null;
    }

    private static synchronized List<InetAddress> activeDnsServers() {
        return current != null ? current.activeDns : new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private static List<RouteInfo> collectRoutes(LinkProperties properties) {
        try {
            Object v = LinkProperties.class.getMethod("getAllRoutes").invoke(properties);
            if (v instanceof List<?>) return (List<RouteInfo>) v;
        } catch (Throwable ignored) { }
        return properties.getRoutes();
    }

    @SuppressWarnings("unchecked")
    private static List<LinkAddress> collectLinkAddresses(LinkProperties properties) {
        try {
            Object v = LinkProperties.class.getMethod("getAllLinkAddresses").invoke(properties);
            if (v instanceof List<?>) return (List<LinkAddress>) v;
        } catch (Throwable ignored) { }
        return properties.getLinkAddresses();
    }

    // One 16-byte record per IPv4 address. Falls back to NetworkInterface for stacked 464XLAT
    // links so cellular IPv4-via-clat always publishes a default route and address.
    private void write(LinkProperties properties) {
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    boolean hasDefault = false;
                    boolean hasGateway = false;
                    for (RouteInfo r : collectRoutes(properties)) {
                        if (r.isDefaultRoute()) {
                            hasDefault = true;
                            if (r.getDestination().getAddress() instanceof Inet4Address
                                    && r.getGateway() instanceof Inet4Address) {
                                gateway = r.getGateway().getAddress();
                                hasGateway = true;
                                break;
                            }
                        }
                    }
                    int count = 0;
                    for (LinkAddress a : collectLinkAddresses(properties)) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        out.write(a.getAddress().getAddress());
                        int prefix = a.getPrefixLength();
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(gateway);
                        out.writeInt(hasDefault ? 1 : 0);
                        count++;
                    }
                    if (count == 0 && (hasDefault || hasGateway)) {
                        try {
                            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                            while (ifaces != null && ifaces.hasMoreElements()) {
                                NetworkInterface ni = ifaces.nextElement();
                                if (!ni.isUp() || ni.isLoopback()) continue;
                                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                                    out.write(ia.getAddress().getAddress());
                                    int prefix = ia.getNetworkPrefixLength();
                                    out.writeInt(prefix <= 0 ? 0 : -1 << (32 - prefix));
                                    out.write(gateway);
                                    out.writeInt(1);
                                }
                            }
                        } catch (IOException ignored) { }
                    }
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
        } catch (IOException e) {
            tmp.delete();
            file.delete();
            Log.w(TAG, "Cannot update network-v4", e);
        }

        List<InetAddress> dns = properties != null ? properties.getDnsServers() : new ArrayList<>();
        activeDns = new ArrayList<>(dns);
        writeDns(dns);
    }

    private void writeDns(List<InetAddress> servers) {
        File tmp = new File(dnsFile.getParentFile(), "dns-v4.tmp");
        if (servers == null || servers.isEmpty()) {
            tmp.delete();
            dnsFile.delete();
            return;
        }
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            StringBuilder sb = new StringBuilder();
            for (InetAddress a : servers) {
                String host = a.getHostAddress();
                if (host != null && !host.isEmpty()) {
                    sb.append("nameserver ").append(host).append('\n');
                }
            }
            if (sb.length() == 0) {
                tmp.delete();
                dnsFile.delete();
                return;
            }
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(dnsFile)) throw new IOException("Cannot publish dns-v4");
        } catch (IOException e) {
            tmp.delete();
            Log.w(TAG, "Cannot update dns-v4", e);
        }
    }

    /** Abstract-namespace Unix socket DNS bridge serving ikernel's net.idroid.resolve4 sysctl. */
    private static final class DnsBridge {
        private static final int MAX_RESULTS = 16;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final SecureRandom random = new SecureRandom();
        private LocalServerSocket server;

        void start() {
            String name = "dev.idroid.panel.dns." + Process.myUid();
            try {
                server = new LocalServerSocket(name);
            } catch (IOException e) {
                Log.w(TAG, "Cannot start DNS bridge on " + name, e);
                return;
            }
            Thread t = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        LocalSocket client = server.accept();
                        pool.execute(() -> handle(client));
                    } catch (IOException e) {
                        break;
                    }
                }
            }, "dns-bridge");
            t.setDaemon(true);
            t.start();
        }

        private void handle(LocalSocket client) {
            try (LocalSocket s = client) {
                s.setSoTimeout(4000);
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                byte[] buf = new byte[260];
                int n = 0;
                while (n < buf.length) {
                    int b = in.read();
                    if (b < 0 || b == '\n' || b == '\0') break;
                    buf[n++] = (byte) b;
                }
                String host = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                while (host.endsWith(".")) host = host.substring(0, host.length() - 1);

                List<byte[]> v4 = resolveV4(host);
                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                int count = Math.min(v4.size(), MAX_RESULTS);
                out.writeInt(count);
                for (int i = 0; i < count; i++) out.write(v4.get(i));
                out.flush();
            } catch (IOException ignored) { }
        }

        private List<byte[]> resolveV4(String host) {
            List<byte[]> out = new ArrayList<>();
            if (host.isEmpty() || host.length() > 253) return out;

            Network net = activeNetwork();
            if (net != null) {
                try {
                    collectV4(net.getAllByName(host), out);
                } catch (UnknownHostException ignored) { }
            }
            if (out.isEmpty()) {
                try {
                    collectV4(InetAddress.getAllByName(host), out);
                } catch (UnknownHostException ignored) { }
            }
            if (out.isEmpty()) {
                queryUdpDns(host, net, out);
            }
            return out;
        }

        private static void collectV4(InetAddress[] addrs, List<byte[]> out) {
            if (addrs == null) return;
            for (InetAddress a : addrs) {
                if (a instanceof Inet4Address) {
                    out.add(a.getAddress());
                    if (out.size() >= MAX_RESULTS) break;
                }
            }
        }

        private void queryUdpDns(String host, Network net, List<byte[]> out) {
            byte[] query = buildDnsQuery(host);
            if (query == null) return;
            List<InetAddress> servers = new ArrayList<>(activeDnsServers());
            try {
                servers.add(InetAddress.getByName("1.1.1.1"));
                servers.add(InetAddress.getByName("8.8.8.8"));
            } catch (UnknownHostException ignored) { }
            for (InetAddress dns : servers) {
                if (!(dns instanceof Inet4Address)) continue;
                try (DatagramSocket ds = new DatagramSocket()) {
                    ds.setSoTimeout(2000);
                    if (net != null) {
                        try {
                            net.bindSocket(ds);
                        } catch (IOException ignored) { }
                    }
                    ds.send(new DatagramPacket(query, query.length, dns, 53));
                    byte[] resp = new byte[512];
                    DatagramPacket packet = new DatagramPacket(resp, resp.length);
                    ds.receive(packet);
                    parseDnsAnswers(query, resp, packet.getLength(), out);
                    if (!out.isEmpty()) return;
                } catch (IOException ignored) { }
            }
        }

        private byte[] buildDnsQuery(String host) {
            String[] labels = host.split("\\.");
            byte[] pkt = new byte[512];
            int txid = random.nextInt() & 0xffff;
            pkt[0] = (byte) (txid >> 8);
            pkt[1] = (byte) (txid & 0xff);
            pkt[2] = 0x01; // RD=1
            pkt[5] = 0x01; // QDCOUNT=1
            int off = 12;
            for (String label : labels) {
                if (label.isEmpty()) continue;
                byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > 63 || off + 1 + bytes.length + 5 > pkt.length) return null;
                pkt[off++] = (byte) bytes.length;
                System.arraycopy(bytes, 0, pkt, off, bytes.length);
                off += bytes.length;
            }
            pkt[off++] = 0;
            pkt[off++] = 0;
            pkt[off++] = 1; // QTYPE = A
            pkt[off++] = 0;
            pkt[off++] = 1; // QCLASS = IN
            byte[] trimmed = new byte[off];
            System.arraycopy(pkt, 0, trimmed, 0, off);
            return trimmed;
        }

        private static void parseDnsAnswers(byte[] query, byte[] resp, int len, List<byte[]> out) {
            if (len < query.length) return;
            if (resp[0] != query[0] || resp[1] != query[1]) return;
            if ((resp[2] & 0x80) == 0 || (resp[3] & 0x0f) != 0) return;
            int an = ((resp[6] & 0xff) << 8) | (resp[7] & 0xff);
            int off = query.length;
            for (int i = 0; i < an && off < len && out.size() < MAX_RESULTS; i++) {
                off = skipName(resp, len, off);
                if (off + 10 > len) break;
                int rtype = ((resp[off] & 0xff) << 8) | (resp[off + 1] & 0xff);
                int rclass = ((resp[off + 2] & 0xff) << 8) | (resp[off + 3] & 0xff);
                int rdlen = ((resp[off + 8] & 0xff) << 8) | (resp[off + 9] & 0xff);
                off += 10;
                if (off + rdlen > len) break;
                if (rtype == 1 && rclass == 1 && rdlen == 4) {
                    byte[] addr = new byte[4];
                    System.arraycopy(resp, off, addr, 0, 4);
                    out.add(addr);
                }
                off += rdlen;
            }
        }

        private static int skipName(byte[] buf, int len, int off) {
            for (int hops = 0; hops < 64 && off < len; hops++) {
                int b = buf[off] & 0xff;
                if (b == 0) return off + 1;
                if ((b & 0xc0) == 0xc0) return off + 2 <= len ? off + 2 : len;
                off += 1 + b;
            }
            return len;
        }
    }
}
