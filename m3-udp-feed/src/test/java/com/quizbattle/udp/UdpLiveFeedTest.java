package com.quizbattle.udp;

import com.quizbattle.common.LiveFeedListener;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class UdpLiveFeedTest {

    @Test
    void publisherAndReceiverDeliverCountdownAndLeaderboardOverLoopback() throws Exception {
        CountDownLatch cdLatch = new CountDownLatch(1);
        CountDownLatch lbLatch = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        try (UdpLiveFeedReceiver receiver = new UdpLiveFeedReceiver(0, "broadcast", "230.0.0.1")) {
            receiver.start(new LiveFeedListener() {
                @Override
                public void onCountdown(String roomId, int secondsLeft) {
                    events.add("CD:" + roomId + ":" + secondsLeft);
                    cdLatch.countDown();
                }

                @Override
                public void onLeaderboard(String roomId, Map<String, Integer> scores) {
                    events.add("LB:" + roomId + ":" + scores.get("alice"));
                    lbLatch.countDown();
                }
            });

            try (UdpLiveFeedPublisher publisher = new UdpLiveFeedPublisher(
                    receiver.port(), "broadcast", "230.0.0.1",
                    List.of(InetAddress.getLoopbackAddress()))) {
                publisher.publishCountdown("r1", 10);
                publisher.publishLeaderboard("r1", Map.of("alice", 150));

                assertTrue(cdLatch.await(3, TimeUnit.SECONDS), "Countdown not received");
                assertTrue(lbLatch.await(3, TimeUnit.SECONDS), "Leaderboard not received");
            }
        }

        assertTrue(events.contains("CD:r1:10"));
        assertTrue(events.contains("LB:r1:150"));
    }

    @Test
    void receiverDropsOutOfOrderAndDuplicatePacketsPerRoom() throws Exception {
        List<Integer> received = new ArrayList<>();
        try (UdpLiveFeedReceiver receiver = new UdpLiveFeedReceiver(0, "broadcast", "230.0.0.1")) {
            LiveFeedListener listener = new LiveFeedListener() {
                @Override
                public void onCountdown(String roomId, int secondsLeft) {
                    received.add(secondsLeft);
                }

                @Override
                public void onLeaderboard(String roomId, Map<String, Integer> scores) {
                }
            };

            receiver.dispatchPacket(new UdpCodec.CountdownPacket(1, "r1", 15), listener);
            receiver.dispatchPacket(new UdpCodec.CountdownPacket(3, "r1", 13), listener);
            // Reordered / duplicate packets for r1 must be dropped
            receiver.dispatchPacket(new UdpCodec.CountdownPacket(2, "r1", 14), listener);
            receiver.dispatchPacket(new UdpCodec.CountdownPacket(3, "r1", 13), listener);
            // Independent room r2 with seq 1 is still accepted
            receiver.dispatchPacket(new UdpCodec.CountdownPacket(1, "r2", 9), listener);
            receiver.dispatchPacket(new UdpCodec.CountdownPacket(4, "r1", 12), listener);
        }

        assertEquals(List.of(15, 13, 9, 12), received);
    }

    @Test
    void publisherEnforcesFourDatagramsPerSecondPerRoom() throws Exception {
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        try (UdpLiveFeedReceiver receiver = new UdpLiveFeedReceiver(0, "broadcast", "230.0.0.1")) {
            receiver.start(new LiveFeedListener() {
                @Override
                public void onCountdown(String roomId, int secondsLeft) {
                    received.add(secondsLeft);
                }

                @Override
                public void onLeaderboard(String roomId, Map<String, Integer> scores) {
                }
            });

            try (UdpLiveFeedPublisher publisher = new UdpLiveFeedPublisher(
                    receiver.port(), "broadcast", "230.0.0.1",
                    List.of(InetAddress.getLoopbackAddress()))) {
                for (int i = 20; i >= 1; i--) {
                    publisher.publishCountdown("r1", i);
                }
                Thread.sleep(200);
            }
        }

        assertTrue(received.size() <= 4, "Expected at most 4 packets/sec/room, got " + received.size());
        assertFalse(received.isEmpty(), "Expected at least 1 packet received");
    }

    @Test
    void twoReceiversOnSamePortReceiveBroadcastOrMulticast() throws Exception {
        CountDownLatch r1Latch = new CountDownLatch(1);
        CountDownLatch r2Latch = new CountDownLatch(1);

        try (UdpLiveFeedReceiver r1 = new UdpLiveFeedReceiver(0, "multicast", "230.0.0.1")) {
            r1.start(new LiveFeedListener() {
                @Override public void onCountdown(String roomId, int secondsLeft) { r1Latch.countDown(); }
                @Override public void onLeaderboard(String roomId, Map<String, Integer> scores) { }
            });
            int port = r1.port();
            try (UdpLiveFeedReceiver r2 = new UdpLiveFeedReceiver(port, "multicast", "230.0.0.1");
                 UdpLiveFeedPublisher pub = new UdpLiveFeedPublisher(port, "multicast", "230.0.0.1")) {
                r2.start(new LiveFeedListener() {
                    @Override public void onCountdown(String roomId, int secondsLeft) { r2Latch.countDown(); }
                    @Override public void onLeaderboard(String roomId, Map<String, Integer> scores) { }
                });
                pub.publishCountdown("r1", 9);
                assertTrue(r1Latch.await(2, TimeUnit.SECONDS), "Multicast receiver 1 missed countdown");
                assertTrue(r2Latch.await(2, TimeUnit.SECONDS), "Multicast receiver 2 missed countdown");
            }
        }
    }
}
