package com.quizbattle.udp;

import com.quizbattle.common.AppConfig;
import com.quizbattle.common.LiveFeedPublisher;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Publishes countdown ticks ({@code QB_CD}) and live leaderboard updates ({@code QB_LB})
 * over UDP broadcast or multicast on {@code udp.feed.port}.
 * Rate-limited to at most 4 datagrams per second per room.
 */
public final class UdpLiveFeedPublisher implements LiveFeedPublisher {

    private static final Logger LOG = Logger.getLogger(UdpLiveFeedPublisher.class.getName());
    private static final int DEFAULT_FEED_PORT = 5052;
    private static final String DEFAULT_MODE = "broadcast";
    private static final String DEFAULT_MULTICAST_GROUP = "230.0.0.1";
    private static final int MAX_DATAGRAMS_PER_SECOND_PER_ROOM = 4;
    private static final long ONE_SECOND_NANOS = 1_000_000_000L;

    private final int feedPort;
    private final boolean multicastMode;
    private final InetAddress multicastAddress;
    private final List<InetAddress> explicitTargets;
    private final DatagramSocket socket;
    private final AtomicLong sequence = new AtomicLong(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, Deque<Long>> roomSendTimestamps = new ConcurrentHashMap<>();

    public UdpLiveFeedPublisher(AppConfig config) throws IOException {
        this(
                config == null ? DEFAULT_FEED_PORT : config.getInt("udp.feed.port", DEFAULT_FEED_PORT),
                config == null ? DEFAULT_MODE : config.getString("udp.feed.mode", DEFAULT_MODE),
                config == null ? DEFAULT_MULTICAST_GROUP : config.getString("udp.multicast.group", DEFAULT_MULTICAST_GROUP)
        );
    }

    public UdpLiveFeedPublisher(int feedPort, String mode, String multicastGroup) throws IOException {
        this(feedPort, mode, multicastGroup, null);
    }

    UdpLiveFeedPublisher(int feedPort, String mode, String multicastGroup, List<InetAddress> explicitTargets)
            throws IOException {
        if (feedPort <= 0 || feedPort > 65535) {
            throw new IllegalArgumentException("Invalid feed port: " + feedPort);
        }
        this.feedPort = feedPort;
        this.multicastMode = "multicast".equalsIgnoreCase(mode == null ? "" : mode.trim());
        this.explicitTargets = explicitTargets == null ? null : List.copyOf(explicitTargets);

        if (this.multicastMode) {
            String group = (multicastGroup == null || multicastGroup.isBlank()) ? DEFAULT_MULTICAST_GROUP : multicastGroup.trim();
            InetAddress addr = InetAddress.getByName(group);
            if (!addr.isMulticastAddress()) {
                throw new IllegalArgumentException("Not a multicast address: " + group);
            }
            this.multicastAddress = addr;
            MulticastSocket mSocket = new MulticastSocket();
            mSocket.setTimeToLive(1);
            this.socket = mSocket;
        } else {
            this.multicastAddress = null;
            DatagramSocket dSocket = new DatagramSocket();
            dSocket.setBroadcast(true);
            this.socket = dSocket;
        }
    }

    @Override
    public void publishCountdown(String roomId, int secondsLeft) {
        if (closed.get() || roomId == null || roomId.isBlank() || secondsLeft < 0) {
            return;
        }
        if (!allowSend(roomId)) {
            return;
        }
        long seq = sequence.incrementAndGet();
        byte[] payload = UdpCodec.encodeCountdown(seq, roomId, secondsLeft);
        sendDatagram(payload);
    }

    @Override
    public void publishLeaderboard(String roomId, Map<String, Integer> scores) {
        if (closed.get() || roomId == null || roomId.isBlank() || scores == null) {
            return;
        }
        if (!allowSend(roomId)) {
            return;
        }
        long seq = sequence.incrementAndGet();
        byte[] payload = UdpCodec.encodeLeaderboard(seq, roomId, scores);
        sendDatagram(payload);
    }

    private boolean allowSend(String roomId) {
        long now = System.nanoTime();
        Deque<Long> timestamps = roomSendTimestamps.computeIfAbsent(roomId, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= ONE_SECOND_NANOS) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= MAX_DATAGRAMS_PER_SECOND_PER_ROOM) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    private void sendDatagram(byte[] payload) {
        if (closed.get() || socket.isClosed()) {
            return;
        }
        if (explicitTargets != null) {
            for (InetAddress target : explicitTargets) {
                sendSingle(payload, target);
            }
            return;
        }
        if (multicastMode) {
            sendSingle(payload, multicastAddress);
            return;
        }
        for (InetAddress target : collectBroadcastTargets()) {
            sendSingle(payload, target);
        }
    }

    private void sendSingle(byte[] payload, InetAddress target) {
        if (closed.get() || socket.isClosed()) {
            return;
        }
        try {
            socket.send(new DatagramPacket(payload, payload.length, target, feedPort));
        } catch (IOException e) {
            if (!closed.get()) {
                LOG.log(Level.FINE, "UDP live feed send to {0} failed: {1}",
                        new Object[]{target.getHostAddress(), e.getMessage()});
            }
        }
    }

    private static List<InetAddress> collectBroadcastTargets() {
        Set<InetAddress> targets = new LinkedHashSet<>();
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
        }

        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (IOException ignored) {
        }
        targets.add(InetAddress.getLoopbackAddress());
        return new ArrayList<>(targets);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            socket.close();
        }
    }
}
