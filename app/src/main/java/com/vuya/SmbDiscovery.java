package com.vuya;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Finds SMB file servers on the local network: those announcing themselves over mDNS / Bonjour
 * (_smb._tcp: macOS, Linux with Avahi, most NAS boxes), and those answering NetBIOS name queries
 * (Windows, Samba). Results are hosts only; whether they need a password shows when they are opened.
 */
final class SmbDiscovery {
    private static final String TAG = "Vuya.SmbDiscovery";
    private static final int NETBIOS_PORT = 137;
    private static final int MAX_SCANNED_HOSTS = 1024;

    static final class Host {
        final String name;
        final String address;

        Host(String name, String address) {
            this.name = name;
            this.address = address;
        }
    }

    private SmbDiscovery() {}

    /** Searches for about {@code timeoutMs}; results keyed by address, mDNS names preferred. */
    static List<Host> discover(Context context, int timeoutMs) {
        final Map<String, Host> found = Collections.synchronizedMap(new LinkedHashMap<>());
        final Thread netbios = new Thread(() -> {
            for (Host host : netbios(timeoutMs)) found.putIfAbsent(host.address, host);
        }, "SmbDiscovery.NetBIOS");
        netbios.start();
        for (Host host : mdns(context, timeoutMs)) found.put(host.address, host);
        try {
            netbios.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (found) {
            return new ArrayList<>(found.values());
        }
    }

    // mDNS ---------------------------------------------------------------------------------------

    private static List<Host> mdns(Context context, int timeoutMs) {
        final NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        final List<NsdServiceInfo> services = Collections.synchronizedList(new ArrayList<>());
        final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo service) { services.add(service); }
            @Override public void onServiceLost(NsdServiceInfo service) {}
            @Override public void onDiscoveryStarted(String serviceType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "mDNS discovery failed: " + errorCode);
            }
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
        };
        final List<Host> hosts = new ArrayList<>();
        try {
            nsd.discoverServices("_smb._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
            Thread.sleep(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return hosts;
        } catch (RuntimeException e) {
            Log.w(TAG, "mDNS discovery unavailable", e);
            return hosts;
        } finally {
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (RuntimeException ignored) {
            }
        }
        final List<NsdServiceInfo> snapshot;
        synchronized (services) {
            snapshot = new ArrayList<>(services);
        }
        // Older Android resolves one service at a time.
        for (NsdServiceInfo service : snapshot) {
            final CountDownLatch done = new CountDownLatch(1);
            final InetAddress[] address = new InetAddress[1];
            nsd.resolveService(service, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) { done.countDown(); }
                @Override public void onServiceResolved(NsdServiceInfo info) {
                    address[0] = info.getHost();
                    done.countDown();
                }
            });
            try {
                done.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (address[0] instanceof Inet4Address) hosts.add(new Host(service.getServiceName(), address[0].getHostAddress()));
        }
        return hosts;
    }

    // NetBIOS ------------------------------------------------------------------------------------

    /**
     * Sends a NetBIOS node status query to every address of the local IPv4 subnets and keeps the
     * hosts that report a file server name (suffix 0x20).
     */
    private static List<Host> netbios(int timeoutMs) {
        final List<Host> hosts = new ArrayList<>();
        try (DatagramSocket socket = new DatagramSocket()) {
            final byte[] query = nodeStatusQuery();
            for (InetAddress address : subnetAddresses()) {
                socket.send(new DatagramPacket(query, query.length, address, NETBIOS_PORT));
            }
            final long deadline = System.currentTimeMillis() + timeoutMs;
            final byte[] buffer = new byte[1024];
            while (true) {
                final long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                socket.setSoTimeout((int) remaining);
                final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                final String name = fileServerName(packet.getData(), packet.getLength());
                if (name != null) hosts.add(new Host(name, packet.getAddress().getHostAddress()));
            }
        } catch (IOException e) {
            Log.w(TAG, "NetBIOS scan failed", e);
        }
        return hosts;
    }

    private static List<InetAddress> subnetAddresses() throws IOException {
        final List<InetAddress> addresses = new ArrayList<>();
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp() || network.isLoopback()) continue;
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                if (!(address.getAddress() instanceof Inet4Address)) continue;
                final int prefix = address.getNetworkPrefixLength();
                if (prefix < 22 || prefix > 30) continue;  // only small (home) networks
                final byte[] own = address.getAddress().getAddress();
                final int ip = ((own[0] & 0xff) << 24) | ((own[1] & 0xff) << 16) | ((own[2] & 0xff) << 8) | (own[3] & 0xff);
                final int mask = -1 << (32 - prefix);
                for (int host = 1; host < ~mask && addresses.size() < MAX_SCANNED_HOSTS; host++) {
                    final int target = (ip & mask) | host;
                    if (target == ip) continue;
                    addresses.add(InetAddress.getByAddress(new byte[] {
                            (byte) (target >> 24), (byte) (target >> 16), (byte) (target >> 8), (byte) target}));
                }
            }
        }
        return addresses;
    }

    /** NBSTAT request for the wildcard name "*". */
    private static byte[] nodeStatusQuery() {
        final byte[] packet = new byte[50];
        packet[0] = 0x56;  // transaction id
        packet[1] = 0x75;
        packet[5] = 1;     // one question
        packet[12] = 32;   // encoded name length
        final byte[] name = new byte[16];
        name[0] = '*';
        for (int i = 0; i < 16; i++) {
            packet[13 + 2 * i] = (byte) ('A' + ((name[i] >> 4) & 0x0f));
            packet[14 + 2 * i] = (byte) ('A' + (name[i] & 0x0f));
        }
        packet[46] = 0;
        packet[47] = 0x21;  // NBSTAT
        packet[49] = 1;     // IN
        return packet;
    }

    /** The unique name registered with suffix 0x20 (file server service) in a node status reply, or null. */
    private static String fileServerName(byte[] data, int length) {
        int position = 12;
        if (position >= length) return null;
        // Answer name: a pointer, or the 32-character encoded name.
        position += (data[position] & 0xc0) == 0xc0 ? 2 : (data[position] & 0xff) + 2;
        position += 10;  // type, class, TTL, data length
        if (position >= length) return null;
        final int count = data[position++] & 0xff;
        for (int i = 0; i < count && position + 18 <= length; i++, position += 18) {
            final int suffix = data[position + 15] & 0xff;
            final boolean group = (data[position + 16] & 0x80) != 0;
            if (suffix == 0x20 && !group) return new String(data, position, 15, StandardCharsets.US_ASCII).trim();
        }
        return null;
    }
}
