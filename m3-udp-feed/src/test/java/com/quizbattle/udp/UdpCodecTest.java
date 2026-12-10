package com.quizbattle.udp;

import com.quizbattle.common.ServerInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class UdpCodecTest {

    @Test
    void discoverRoundTrip() {
        byte[] encoded = UdpCodec.encodeDiscover();
        assertEquals("QB_DISCOVER|1", new String(encoded, StandardCharsets.UTF_8));
        assertTrue(UdpCodec.isDiscover(encoded, encoded.length));
        assertFalse(UdpCodec.isDiscover("QB_DISCOVER|2".getBytes(StandardCharsets.UTF_8), 13));
        assertFalse(UdpCodec.isDiscover(new byte[513], 513));
    }

    @Test
    void serverReplyRoundTripWithEscaping() {
        ServerInfo original = new ServerInfo("Campus|Quiz\\Server", "127.0.0.1", 5050, 5443);
        byte[] encoded = UdpCodec.encodeServerReply(original);
        assertTrue(encoded.length <= UdpCodec.MAX_DATAGRAM_BYTES);

        Optional<ServerInfo> decoded = UdpCodec.decodeServerReply(encoded, encoded.length, "192.168.1.10");
        assertTrue(decoded.isPresent());
        assertEquals("Campus|Quiz\\Server", decoded.get().name());
        assertEquals("192.168.1.10", decoded.get().host());
        assertEquals(5050, decoded.get().gatewayPort());
        assertEquals(5443, decoded.get().tlsPort());
    }

    @Test
    void countdownRoundTripAndRejectMalformed() {
        byte[] encoded = UdpCodec.encodeCountdown(42, "r1", 12);
        assertEquals("QB_CD|42|r1|12", new String(encoded, StandardCharsets.UTF_8));

        Optional<UdpCodec.FeedPacket> decoded = UdpCodec.decodeFeedPacket(encoded, encoded.length);
        assertTrue(decoded.isPresent());
        assertEquals(new UdpCodec.CountdownPacket(42, "r1", 12), decoded.get());

        assertTrue(UdpCodec.decodeFeedPacket("QB_CD|-1|r1|5".getBytes(StandardCharsets.UTF_8), 13).isEmpty());
        assertTrue(UdpCodec.decodeFeedPacket("QB_CD|1|r1|-1".getBytes(StandardCharsets.UTF_8), 13).isEmpty());
        assertTrue(UdpCodec.decodeFeedPacket("GARBAGE".getBytes(StandardCharsets.UTF_8), 7).isEmpty());
    }

    @Test
    void leaderboardRoundTripAnd512ByteCap() {
        LinkedHashMap<String, Integer> scores = new LinkedHashMap<>();
        scores.put("alice", 320);
        scores.put("bob", 210);
        byte[] encoded = UdpCodec.encodeLeaderboard(7, "r3", scores);
        assertEquals("QB_LB|7|r3|alice:320;bob:210", new String(encoded, StandardCharsets.UTF_8));

        Optional<UdpCodec.FeedPacket> decoded = UdpCodec.decodeFeedPacket(encoded, encoded.length);
        assertTrue(decoded.isPresent());
        UdpCodec.LeaderboardPacket lb = assertInstanceOf(UdpCodec.LeaderboardPacket.class, decoded.get());
        assertEquals(7, lb.seq());
        assertEquals("r3", lb.roomId());
        assertEquals(Map.of("alice", 320, "bob", 210), lb.scores());

        // Oversized leaderboard is safely truncated to fit within 512 bytes
        LinkedHashMap<String, Integer> many = new LinkedHashMap<>();
        for (int i = 0; i < 60; i++) {
            many.put("player_" + i, 1000 - i);
        }
        byte[] capped = UdpCodec.encodeLeaderboard(8, "r3", many);
        assertTrue(capped.length <= UdpCodec.MAX_DATAGRAM_BYTES);
        Optional<UdpCodec.FeedPacket> cappedDecoded = UdpCodec.decodeFeedPacket(capped, capped.length);
        assertTrue(cappedDecoded.isPresent());
        UdpCodec.LeaderboardPacket cappedLb = assertInstanceOf(UdpCodec.LeaderboardPacket.class, cappedDecoded.get());
        assertTrue(cappedLb.scores().containsKey("player_0"));
        assertTrue(cappedLb.scores().size() < 60);
    }

    @Test
    void emptyLeaderboardRoundTrip() {
        byte[] encoded = UdpCodec.encodeLeaderboard(1, "r1", Map.of());
        Optional<UdpCodec.FeedPacket> decoded = UdpCodec.decodeFeedPacket(encoded, encoded.length);
        assertTrue(decoded.isPresent());
        UdpCodec.LeaderboardPacket lb = assertInstanceOf(UdpCodec.LeaderboardPacket.class, decoded.get());
        assertTrue(lb.scores().isEmpty());
    }
}
