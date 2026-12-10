package com.quizbattle.udp;

import com.quizbattle.common.ServerInfo;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Encodes and decodes UDP discovery and live-feed datagrams per docs/PROTOCOL.md section 4.
 * Maximum datagram size is 512 bytes UTF-8. Malformed or oversized datagrams are ignored.
 */
final class UdpCodec {

    static final int MAX_DATAGRAM_BYTES = 512;
    static final String VERSION = "1";

    private static final String TYPE_DISCOVER = "QB_DISCOVER";
    private static final String TYPE_SERVER = "QB_SERVER";
    private static final String TYPE_COUNTDOWN = "QB_CD";
    private static final String TYPE_LEADERBOARD = "QB_LB";

    private UdpCodec() {
    }

    sealed interface FeedPacket permits CountdownPacket, LeaderboardPacket {
        long seq();
        String roomId();
    }

    record CountdownPacket(long seq, String roomId, int secondsLeft) implements FeedPacket {
    }

    record LeaderboardPacket(long seq, String roomId, Map<String, Integer> scores) implements FeedPacket {
    }

    static byte[] encodeDiscover() {
        return (TYPE_DISCOVER + "|" + VERSION).getBytes(StandardCharsets.UTF_8);
    }

    static boolean isDiscover(byte[] data, int length) {
        Optional<List<String>> fieldsOpt = decodeFields(data, length);
        if (fieldsOpt.isEmpty()) {
            return false;
        }
        List<String> fields = fieldsOpt.get();
        return fields.size() == 2
                && TYPE_DISCOVER.equals(fields.get(0))
                && VERSION.equals(fields.get(1));
    }

    static byte[] encodeServerReply(ServerInfo info) {
        String text = TYPE_SERVER
                + "|" + VERSION
                + "|" + escapeField(info.name())
                + "|" + info.gatewayPort()
                + "|" + info.tlsPort();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DATAGRAM_BYTES) {
            throw new IllegalArgumentException("Server reply datagram exceeds " + MAX_DATAGRAM_BYTES + " bytes");
        }
        return bytes;
    }

    static Optional<ServerInfo> decodeServerReply(byte[] data, int length, String senderHost) {
        if (senderHost == null || senderHost.isBlank()) {
            return Optional.empty();
        }
        Optional<List<String>> fieldsOpt = decodeFields(data, length);
        if (fieldsOpt.isEmpty()) {
            return Optional.empty();
        }
        List<String> fields = fieldsOpt.get();
        if (fields.size() != 5
                || !TYPE_SERVER.equals(fields.get(0))
                || !VERSION.equals(fields.get(1))) {
            return Optional.empty();
        }
        String name = fields.get(2);
        if (name.isEmpty()) {
            return Optional.empty();
        }
        try {
            int gatewayPort = Integer.parseInt(fields.get(3));
            int tlsPort = Integer.parseInt(fields.get(4));
            return Optional.of(new ServerInfo(name, senderHost, gatewayPort, tlsPort));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    static byte[] encodeCountdown(long seq, String roomId, int secondsLeft) {
        if (seq < 0 || roomId == null || roomId.isBlank() || secondsLeft < 0) {
            throw new IllegalArgumentException("Invalid countdown parameters");
        }
        String text = TYPE_COUNTDOWN
                + "|" + seq
                + "|" + escapeField(roomId)
                + "|" + secondsLeft;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DATAGRAM_BYTES) {
            throw new IllegalArgumentException("Countdown datagram exceeds " + MAX_DATAGRAM_BYTES + " bytes");
        }
        return bytes;
    }

    static byte[] encodeLeaderboard(long seq, String roomId, Map<String, Integer> scores) {
        if (seq < 0 || roomId == null || roomId.isBlank() || scores == null) {
            throw new IllegalArgumentException("Invalid leaderboard parameters");
        }
        String prefix = TYPE_LEADERBOARD + "|" + seq + "|" + escapeField(roomId) + "|";
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        if (prefixBytes.length > MAX_DATAGRAM_BYTES) {
            throw new IllegalArgumentException("Leaderboard prefix exceeds " + MAX_DATAGRAM_BYTES + " bytes");
        }

        StringBuilder payload = new StringBuilder();
        for (Map.Entry<String, Integer> entry : scores.entrySet()) {
            String player = entry.getKey();
            Integer score = entry.getValue();
            if (player == null || player.isBlank() || score == null) {
                continue;
            }
            String item = sanitizeScoreToken(player) + ":" + score;
            String candidate = payload.length() == 0 ? item : payload + ";" + item;
            byte[] candidateBytes = (prefix + candidate).getBytes(StandardCharsets.UTF_8);
            if (candidateBytes.length > MAX_DATAGRAM_BYTES) {
                break;
            }
            payload.setLength(0);
            payload.append(candidate);
        }
        return (prefix + payload).getBytes(StandardCharsets.UTF_8);
    }

    static Optional<FeedPacket> decodeFeedPacket(byte[] data, int length) {
        Optional<List<String>> fieldsOpt = decodeFields(data, length);
        if (fieldsOpt.isEmpty()) {
            return Optional.empty();
        }
        List<String> fields = fieldsOpt.get();
        if (fields.size() != 4) {
            return Optional.empty();
        }

        String type = fields.get(0);
        long seq;
        try {
            seq = Long.parseLong(fields.get(1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        String roomId = fields.get(2);
        if (seq < 0 || roomId.isBlank()) {
            return Optional.empty();
        }

        if (TYPE_COUNTDOWN.equals(type)) {
            try {
                int secondsLeft = Integer.parseInt(fields.get(3));
                if (secondsLeft < 0) {
                    return Optional.empty();
                }
                return Optional.of(new CountdownPacket(seq, roomId, secondsLeft));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }

        if (TYPE_LEADERBOARD.equals(type)) {
            Optional<Map<String, Integer>> scoresOpt = parseScores(fields.get(3));
            return scoresOpt.map(scores -> new LeaderboardPacket(seq, roomId, scores));
        }

        return Optional.empty();
    }

    private static Optional<Map<String, Integer>> parseScores(String payload) {
        if (payload.isEmpty()) {
            return Optional.of(Map.of());
        }
        LinkedHashMap<String, Integer> scores = new LinkedHashMap<>();
        String[] entries = payload.split(";", -1);
        for (String entry : entries) {
            String[] pair = entry.split(":", -1);
            if (pair.length != 2 || pair[0].isBlank()) {
                return Optional.empty();
            }
            try {
                scores.put(pair[0], Integer.parseInt(pair[1]));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        return Optional.of(Collections.unmodifiableMap(scores));
    }

    private static Optional<List<String>> decodeFields(byte[] data, int length) {
        if (data == null || length <= 0 || length > MAX_DATAGRAM_BYTES || length > data.length) {
            return Optional.empty();
        }
        String raw = new String(data, 0, length, StandardCharsets.UTF_8);
        if (raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0 || raw.indexOf('\0') >= 0) {
            return Optional.empty();
        }

        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean escaping = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (escaping) {
                switch (c) {
                    case '\\' -> current.append('\\');
                    case '|' -> current.append('|');
                    case 'n' -> current.append('\n');
                    default -> current.append('\\').append(c);
                }
                escaping = false;
            } else if (c == '\\') {
                escaping = true;
            } else if (c == '|') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return Optional.of(parts);
    }

    private static String escapeField(String field) {
        if (field == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(field.length());
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '|' -> sb.append("\\|");
                case '\n' -> sb.append("\\n");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sanitizeScoreToken(String value) {
        return value.replace("|", "_").replace(":", "_").replace(";", "_").replace("\\", "_");
    }
}
