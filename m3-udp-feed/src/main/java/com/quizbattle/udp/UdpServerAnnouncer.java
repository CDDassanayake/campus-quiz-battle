package com.quizbattle.udp;

import com.quizbattle.common.AppConfig;
import com.quizbattle.common.ServerAnnouncer;
import com.quizbattle.common.ServerInfo;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Listens on the UDP discovery port and replies to {@code QB_DISCOVER|1} datagrams
 * with {@code QB_SERVER|1|name|gatewayPort|tlsPort}.
 */
public final class UdpServerAnnouncer implements ServerAnnouncer {

    private static final Logger LOG = Logger.getLogger(UdpServerAnnouncer.class.getName());
    private static final int DEFAULT_DISCOVERY_PORT = 5051;

    private final int discoveryPort;
    private volatile boolean running;
    private DatagramSocket socket;
    private Thread listenerThread;
    private int boundPort;

    public UdpServerAnnouncer(AppConfig config) {
        this(config == null ? DEFAULT_DISCOVERY_PORT : config.getInt("udp.discovery.port", DEFAULT_DISCOVERY_PORT));
    }

    public UdpServerAnnouncer(int discoveryPort) {
        if (discoveryPort < 0 || discoveryPort > 65535) {
            throw new IllegalArgumentException("Invalid discovery port: " + discoveryPort);
        }
        this.discoveryPort = discoveryPort;
    }

    @Override
    public synchronized void start(ServerInfo info) throws IOException {
        Objects.requireNonNull(info, "info");
        if (running) {
            return;
        }

        byte[] replyPayload = UdpCodec.encodeServerReply(info);
        DatagramSocket datagramSocket = new DatagramSocket(null);
        datagramSocket.setReuseAddress(true);
        datagramSocket.setBroadcast(true);
        datagramSocket.bind(new InetSocketAddress(discoveryPort));

        this.socket = datagramSocket;
        this.boundPort = datagramSocket.getLocalPort();
        this.running = true;

        Thread thread = new Thread(() -> listenLoop(datagramSocket, replyPayload), "m3-udp-announcer");
        thread.setDaemon(true);
        this.listenerThread = thread;
        thread.start();

        LOG.log(Level.INFO, "UDP ServerAnnouncer listening on port {0}", boundPort);
    }

    public synchronized int port() {
        return boundPort;
    }

    private void listenLoop(DatagramSocket datagramSocket, byte[] replyPayload) {
        byte[] buffer = new byte[UdpCodec.MAX_DATAGRAM_BYTES + 1];
        while (running && !datagramSocket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                datagramSocket.receive(packet);
                if (!UdpCodec.isDiscover(packet.getData(), packet.getLength())) {
                    continue;
                }
                DatagramPacket reply = new DatagramPacket(
                        replyPayload, replyPayload.length, packet.getSocketAddress());
                try {
                    datagramSocket.send(reply);
                } catch (IOException sendError) {
                    if (running) {
                        LOG.log(Level.FINE, "Failed to send discovery reply to {0}: {1}",
                                new Object[]{packet.getSocketAddress(), sendError.getMessage()});
                    }
                }
            } catch (SocketException e) {
                if (running) {
                    LOG.log(Level.WARNING, "Discovery socket error: {0}", e.getMessage());
                }
                break;
            } catch (IOException e) {
                if (running) {
                    LOG.log(Level.WARNING, "Discovery receive error: {0}", e.getMessage());
                }
            }
        }
    }

    @Override
    public synchronized void close() {
        running = false;
        if (socket != null) {
            socket.close();
            socket = null;
        }
        Thread thread = listenerThread;
        listenerThread = null;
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
