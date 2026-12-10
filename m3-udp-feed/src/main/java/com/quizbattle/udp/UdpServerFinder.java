package com.quizbattle.udp;

import com.quizbattle.common.AppConfig;
import com.quizbattle.common.ServerFinder;
import com.quizbattle.common.ServerInfo;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Discovers Quiz Battle servers on the LAN and loopback via UDP broadcast on {@code udp.discovery.port}.
 */
public final class UdpServerFinder implements ServerFinder {

    private static final int DEFAULT_DISCOVERY_PORT = 5051;

    private final int discoveryPort;
    private final List<InetAddress> explicitTargets;

    public UdpServerFinder(AppConfig config) {
        this(config == null ? DEFAULT_DISCOVERY_PORT : config.getInt("udp.discovery.port", DEFAULT_DISCOVERY_PORT));
    }

    public UdpServerFinder(int discoveryPort) {
        this(discoveryPort, null);
    }

    UdpServerFinder(int discoveryPort, List<InetAddress> explicitTargets) {
        if (discoveryPort <= 0 || discoveryPort > 65535) {
            throw new IllegalArgumentException("Invalid discovery port: " + discoveryPort);
        }
        this.discoveryPort = discoveryPort;
        this.explicitTargets = explicitTargets == null ? null : List.copyOf(explicitTargets);
    }

    @Override
    public List<ServerInfo> find(Duration timeout) throws IOException {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Discovery timeout must be positive");
        }

        byte[] probe = UdpCodec.encodeDiscover();
        List<InetAddress> targets = explicitTargets != null ? explicitTargets : collectDiscoveryTargets();

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);

            int sentCount = 0;
            IOException lastSendError = null;
            for (InetAddress target : targets) {
                try {
                    socket.send(new DatagramPacket(probe, probe.length, target, discoveryPort));
                    sentCount++;
                } catch (IOException e) {
                    lastSendError = e;
                }
            }
            if (sentCount == 0 && lastSendError != null) {
                throw lastSendError;
            }

            long deadlineNanos = System.nanoTime() + timeout.toNanos();
            Map<String, ServerInfo> byEndpoint = new LinkedHashMap<>();
            byte[] buffer = new byte[UdpCodec.MAX_DATAGRAM_BYTES + 1];

            while (true) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                int remainingMillis = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (remainingNanos + 999_999L) / 1_000_000L));
                socket.setSoTimeout(remainingMillis);

                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }

                InetAddress sender = packet.getAddress();
                if (sender == null) {
                    continue;
                }
                Optional<ServerInfo> decoded = UdpCodec.decodeServerReply(
                        packet.getData(), packet.getLength(), sender.getHostAddress());
                if (decoded.isPresent()) {
                    ServerInfo info = decoded.get();
                    String key = info.host() + ":" + info.gatewayPort() + ":" + info.tlsPort();
                    byEndpoint.putIfAbsent(key, info);
                }
            }

            return orderAndDeduplicateLocal(new ArrayList<>(byEndpoint.values()));
        }
    }

    private static List<ServerInfo> orderAndDeduplicateLocal(List<ServerInfo> discovered) {
        if (discovered.size() <= 1) {
            return List.copyOf(discovered);
        }

        String loopbackHost = InetAddress.getLoopbackAddress().getHostAddress();
        Set<String> loopbackSignatures = new LinkedHashSet<>();
        for (ServerInfo info : discovered) {
            if (loopbackHost.equals(info.host())) {
                loopbackSignatures.add(signature(info));
            }
        }

        List<ServerInfo> loopbackFirst = new ArrayList<>();
        List<ServerInfo> others = new ArrayList<>();
        for (ServerInfo info : discovered) {
            if (loopbackHost.equals(info.host())) {
                loopbackFirst.add(info);
                continue;
            }
            if (loopbackSignatures.contains(signature(info)) && isLocalAddress(info.host())) {
                continue;
            }
            others.add(info);
        }

        List<ServerInfo> result = new ArrayList<>(loopbackFirst.size() + others.size());
        result.addAll(loopbackFirst);
        result.addAll(others);
        return List.copyOf(result);
    }

    private static String signature(ServerInfo info) {
        return info.name() + "|" + info.gatewayPort() + "|" + info.tlsPort();
    }

    private static boolean isLocalAddress(String host) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isLoopbackAddress() || NetworkInterface.getByInetAddress(addr) != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static List<InetAddress> collectDiscoveryTargets() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        targets.add(InetAddress.getLoopbackAddress());

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                for (InterfaceAddress ifAddr : nic.getInterfaceAddresses()) {
                    InetAddress broadcast = ifAddr.getBroadcast();
                    if (broadcast != null) {
                        targets.add(broadcast);
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall back to global broadcast and loopback.
        }

        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (IOException ignored) {
        }

        return new ArrayList<>(targets);
    }
}
