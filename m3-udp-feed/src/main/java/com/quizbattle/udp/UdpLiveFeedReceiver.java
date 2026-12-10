package com.quizbattle.udp;

import com.quizbattle.common.AppConfig;
import com.quizbattle.common.LiveFeedListener;
import com.quizbattle.common.LiveFeedReceiver;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Listens for UDP live countdown and leaderboard packets on {@code udp.feed.port},
 * drops malformed or out-of-order/duplicate packets per room, and notifies {@link LiveFeedListener}.
 */
public final class UdpLiveFeedReceiver implements LiveFeedReceiver {

    private static final Logger LOG = Logger.getLogger(UdpLiveFeedReceiver.class.getName());
    private static final int DEFAULT_FEED_PORT = 5052;
    private static final String DEFAULT_MODE = "broadcast";
    private static final String DEFAULT_MULTICAST_GROUP = "230.0.0.1";

    private final int feedPort;
    private final boolean multicastMode;
    private final String multicastGroup;
    private final ConcurrentHashMap<String, Long> lastSeqByRoom = new ConcurrentHashMap<>();

    private volatile boolean running;
    private boolean closed;
    private DatagramSocket socket;
    private InetAddress joinedGroup;
    private List<NetworkInterface> joinedInterfaces = List.of();
    private Thread receiverThread;
    private int boundPort;

    public UdpLiveFeedReceiver(AppConfig config) {
        this(
                config == null ? DEFAULT_FEED_PORT : config.getInt("udp.feed.port", DEFAULT_FEED_PORT),
                config == null ? DEFAULT_MODE : config.getString("udp.feed.mode", DEFAULT_MODE),
                config == null ? DEFAULT_MULTICAST_GROUP : config.getString("udp.multicast.group", DEFAULT_MULTICAST_GROUP)
        );
    }

    public UdpLiveFeedReceiver(int feedPort, String mode, String multicastGroup) {
        if (feedPort < 0 || feedPort > 65535) {
            throw new IllegalArgumentException("Invalid feed port: " + feedPort);
        }
        this.feedPort = feedPort;
        this.multicastMode = "multicast".equalsIgnoreCase(mode == null ? "" : mode.trim());
        this.multicastGroup = (multicastGroup == null || multicastGroup.isBlank())
                ? DEFAULT_MULTICAST_GROUP
                : multicastGroup.trim();
    }

    @Override
    public synchronized void start(LiveFeedListener listener) throws IOException {
        Objects.requireNonNull(listener, "listener");
        if (closed) {
            throw new IllegalStateException("Receiver is already closed");
        }
        if (running) {
            return;
        }

        DatagramSocket datagramSocket;
        if (multicastMode) {
            InetAddress groupAddr = InetAddress.getByName(multicastGroup);
            if (!groupAddr.isMulticastAddress()) {
                throw new IllegalArgumentException("Not a multicast address: " + multicastGroup);
            }
            MulticastSocket mSocket = new MulticastSocket(null);
            mSocket.setReuseAddress(true);
            mSocket.bind(new InetSocketAddress(feedPort));
            joinMulticastGroup(mSocket, groupAddr);
            datagramSocket = mSocket;
        } else {
            DatagramSocket dSocket = new DatagramSocket(null);
            dSocket.setReuseAddress(true);
            dSocket.setBroadcast(true);
            dSocket.bind(new InetSocketAddress(feedPort));
            datagramSocket = dSocket;
        }

        this.socket = datagramSocket;
        this.boundPort = datagramSocket.getLocalPort();
        this.running = true;

        Thread thread = new Thread(() -> receiveLoop(datagramSocket, listener), "m3-udp-feed-receiver");
        thread.setDaemon(true);
        this.receiverThread = thread;
        thread.start();

        LOG.log(Level.INFO, "UDP LiveFeedReceiver listening on port {0} (mode={1})",
                new Object[]{boundPort, multicastMode ? "multicast" : "broadcast"});
    }

    public synchronized int port() {
        return boundPort;
    }

    private void joinMulticastGroup(MulticastSocket mSocket, InetAddress groupAddr) throws IOException {
        SocketAddress groupSocketAddr = new InetSocketAddress(groupAddr, feedPort);
        List<NetworkInterface> joined = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!nic.isUp() || !nic.supportsMulticast()) {
                    continue;
                }
                try {
                    mSocket.joinGroup(groupSocketAddr, nic);
                    joined.add(nic);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }

        if (joined.isEmpty()) {
            mSocket.joinGroup(groupSocketAddr, null);
        }
        this.joinedGroup = groupAddr;
        this.joinedInterfaces = joined;
    }

    private void receiveLoop(DatagramSocket datagramSocket, LiveFeedListener listener) {
        byte[] buffer = new byte[UdpCodec.MAX_DATAGRAM_BYTES + 1];
        while (running && !datagramSocket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                datagramSocket.receive(packet);
                Optional<UdpCodec.FeedPacket> decoded = UdpCodec.decodeFeedPacket(
                        packet.getData(), packet.getLength());
                if (decoded.isEmpty()) {
                    continue;
                }
                dispatchPacket(decoded.get(), listener);
            } catch (SocketException e) {
                if (running) {
                    LOG.log(Level.FINE, "Feed receiver socket closed: {0}", e.getMessage());
                }
                break;
            } catch (IOException e) {
                if (running) {
                    LOG.log(Level.WARNING, "Feed receive error: {0}", e.getMessage());
                }
            }
        }
    }

    void dispatchPacket(UdpCodec.FeedPacket packet, LiveFeedListener listener) {
        if (!acceptSequence(packet.roomId(), packet.seq())) {
            return;
        }
        try {
            if (packet instanceof UdpCodec.CountdownPacket countdown) {
                listener.onCountdown(countdown.roomId(), countdown.secondsLeft());
            } else if (packet instanceof UdpCodec.LeaderboardPacket leaderboard) {
                listener.onLeaderboard(leaderboard.roomId(), leaderboard.scores());
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "LiveFeedListener callback failed: {0}", e.getMessage());
        }
    }

    private boolean acceptSequence(String roomId, long seq) {
        boolean[] accepted = new boolean[1];
        lastSeqByRoom.compute(roomId, (key, previous) -> {
            if (previous == null || seq > previous) {
                accepted[0] = true;
                return seq;
            }
            accepted[0] = false;
            return previous;
        });
        return accepted[0];
    }

    @Override
    public synchronized void close() {
        closed = true;
        running = false;
        if (socket instanceof MulticastSocket mSocket && joinedGroup != null) {
            SocketAddress groupSocketAddr = new InetSocketAddress(joinedGroup, boundPort > 0 ? boundPort : feedPort);
            try {
                if (joinedInterfaces.isEmpty()) {
                    mSocket.leaveGroup(groupSocketAddr, null);
                } else {
                    for (NetworkInterface nic : joinedInterfaces) {
                        try {
                            mSocket.leaveGroup(groupSocketAddr, nic);
                        } catch (IOException ignored) {
                        }
                    }
                }
            } catch (IOException ignored) {
            }
            joinedGroup = null;
            joinedInterfaces = List.of();
        }
        if (socket != null) {
            socket.close();
            socket = null;
        }
        Thread thread = receiverThread;
        receiverThread = null;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
