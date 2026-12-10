package com.quizbattle.udp;

import com.quizbattle.common.ServerInfo;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UdpDiscoveryTest {

    @Test
    void finderDiscoversRunningAnnouncerOnLoopback() throws Exception {
        try (UdpServerAnnouncer announcer = new UdpServerAnnouncer(0)) {
            announcer.start(new ServerInfo("Quiz Battle Test", "0.0.0.0", 5050, 5443));

            // Send a malformed packet first to verify the announcer ignores it and stays alive
            try (DatagramSocket probe = new DatagramSocket()) {
                byte[] garbage = "BAD_PACKET|99".getBytes(StandardCharsets.UTF_8);
                probe.send(new DatagramPacket(garbage, garbage.length,
                        InetAddress.getLoopbackAddress(), announcer.port()));
            }

            UdpServerFinder finder = new UdpServerFinder(
                    announcer.port(), List.of(InetAddress.getLoopbackAddress()));
            List<ServerInfo> found = finder.find(Duration.ofSeconds(2));

            assertEquals(1, found.size());
            ServerInfo server = found.get(0);
            assertEquals("Quiz Battle Test", server.name());
            assertEquals(InetAddress.getLoopbackAddress().getHostAddress(), server.host());
            assertEquals(5050, server.gatewayPort());
            assertEquals(5443, server.tlsPort());
        }
    }

    @Test
    void finderReturnsEmptyWhenNoServerResponds() throws Exception {
        int unusedPort;
        try (DatagramSocket s = new DatagramSocket(0)) {
            unusedPort = s.getLocalPort();
        }
        UdpServerFinder finder = new UdpServerFinder(
                unusedPort, List.of(InetAddress.getLoopbackAddress()));
        List<ServerInfo> found = finder.find(Duration.ofMillis(250));
        assertTrue(found.isEmpty());
    }
}
