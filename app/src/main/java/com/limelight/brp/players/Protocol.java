package com.limelight.brp.players;

import android.annotation.TargetApi;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What two players' devices say to each other, and what is refused.
 *
 * The contract is shared with Big Remote Play on Linux, whose
 * docs/comunicacao/02-arquitetura-e-protocolo.md describes it; both programs run
 * the same test vectors (players-protocol.json). Every message is one JSON object
 * behind a four-byte length, inside TLS.
 */
@TargetApi(26)
public final class Protocol {
    public static final int VERSION = 1;
    public static final int OLDEST_VERSION = 1;
    public static final int DEFAULT_PORT = 48210;
    public static final int MAX_FRAME = 128 * 1024;
    public static final int MAX_TEXT = 4000;
    public static final int MAX_NAME = 48;
    public static final int MAX_MEMBERS = 16;
    public static final int MAX_IN_CALL = 4;
    /** The offer of a WebRTC connection comes from the higher rank (Linux has 20). */
    public static final int RANK = 10;

    private static final int MAX_DEPTH = 32;
    private static final Pattern DEVICE_ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ITEM_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern WORD = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final Pattern IPV4 = Pattern.compile("(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(?:\\.(?!$)|$)){4}");
    private static final Pattern IPV6_GROUP = Pattern.compile("[0-9A-Fa-f]{1,4}");

    /** The other side sent something this version does not accept. */
    public static class Refused extends Exception {
        Refused(String what) {
            super(what);
        }
    }

    interface Check {
        boolean accepts(Object value);
    }

    private record Contract(Map<String, Check> required, Map<String, Check> optional) {
    }

    private static final Check DEVICE = value -> value instanceof String text && DEVICE_ID.matcher(text).matches();
    private static final Check ITEM = value -> value instanceof String text && ITEM_ID.matcher(text).matches();
    private static final Check TOKEN = value -> value instanceof String text && WORD.matcher(text).matches();
    private static final Check FLAG = value -> value instanceof Boolean;
    private static final Check NUMBER = value -> (value instanceof Integer || value instanceof Long)
            && ((Number) value).longValue() >= 0 && ((Number) value).longValue() < 1L << 53;
    /** Addresses come only as ice signals, where each is checked, never inside a description. */
    private static final Check SIGNAL = value -> value instanceof JSONObject body && !body.optString("sdp").contains("candidate:");
    private static final Check NAME = text(MAX_NAME, false);
    private static final Check DEVICE_NAME = text(MAX_NAME, true);
    private static final Check PERSON = value -> value instanceof JSONObject person && DEVICE.accepts(person.opt("id"))
            && NAME.accepts(person.opt("name")) && DEVICE_NAME.accepts(person.opt("device"));
    private static final Check MEMBER = value -> PERSON.accepts(value) && NUMBER.accepts(((JSONObject) value).opt("rank"))
            && FLAG.accepts(((JSONObject) value).opt("joined")) && FLAG.accepts(((JSONObject) value).opt("muted"))
            && FLAG.accepts(((JSONObject) value).opt("camera")) && FLAG.accepts(((JSONObject) value).opt("away"));

    private static final Map<String, Contract> MESSAGES = new HashMap<>();

    static {
        Check addresses = list(text(64, false), 16);
        message("hello", "v", NUMBER, "min", NUMBER, "name", NAME, "device", DEVICE_NAME, "platform", TOKEN, "port", NUMBER,
                "caps", list(TOKEN, 32), "rank", NUMBER, "?addrs", addresses);
        message("bye", "reason", TOKEN);
        message("ping");
        message("pong");
        message("pair", "v", NUMBER, "min", NUMBER, "invite", ITEM, "secret", text(64, false), "cert", text(4096, false),
                "name", NAME, "device", DEVICE_NAME, "platform", TOKEN, "port", NUMBER, "?addrs", addresses);
        message("pair.wait", "name", NAME, "device", DEVICE_NAME, "platform", TOKEN);
        message("pair.done");
        message("pair.no", "reason", TOKEN);
        message("msg", "id", ITEM, "conv", (Check) value -> "direct".equals(value) || ITEM.accepts(value),
                "text", text(MAX_TEXT, false), "at", NUMBER, "?re", ITEM, "?from", PERSON);
        message("msg.ok", "ids", list(ITEM, 256));
        message("msg.no", "id", ITEM, "reason", TOKEN);
        message("group", "id", ITEM, "name", NAME, "rev", NUMBER, "members", list(PERSON, MAX_MEMBERS));
        message("group.invite", "id", ITEM, "name", NAME);
        message("group.join", "id", ITEM);
        message("group.leave", "id", ITEM);
        message("group.gone", "id", ITEM);
        message("call.start", "call", ITEM, "group", ITEM, "video", FLAG);
        message("call.ring", "call", ITEM, "from", PERSON, "video", FLAG, "secs", NUMBER, "?group", ITEM);
        for (String type : new String[]{"call.accept", "call.decline", "call.busy", "call.leave", "call.rejoin"}) {
            message(type, "call", ITEM);
        }
        message("call.self", "call", ITEM, "muted", FLAG, "camera", FLAG);
        message("call.stage", "call", ITEM, "on", FLAG);
        message("call.roster", "call", ITEM, "rev", NUMBER, "members", list(MEMBER, MAX_MEMBERS), "?presenter", DEVICE);
        message("call.signal", "call", ITEM, "peer", DEVICE, "kind", TOKEN, "gen", NUMBER, "body", SIGNAL);
        message("call.end", "call", ITEM, "reason", TOKEN);
    }

    private Protocol() {
    }

    /** Pairs of field and check; a field that starts with "?" may be missing. */
    private static void message(String type, Object... fields) {
        Map<String, Check> required = new HashMap<>(), optional = new HashMap<>();
        for (int i = 0; i < fields.length; i += 2) {
            String name = (String) fields[i];
            if (name.startsWith("?")) {
                optional.put(name.substring(1), (Check) fields[i + 1]);
            } else {
                required.put(name, (Check) fields[i + 1]);
            }
        }
        MESSAGES.put(type, new Contract(required, optional));
    }

    /** At most {@code limit} Unicode code points. */
    private static Check text(int limit, boolean empty) {
        return value -> value instanceof String text && text.codePointCount(0, text.length()) <= limit
                && (empty || !strip(text).isEmpty()) && wellFormed(text);
    }

    private static Check list(Check item, int limit) {
        return value -> {
            if (!(value instanceof JSONArray items) || items.length() > limit) {
                return false;
            }
            for (int i = 0; i < items.length(); i++) {
                if (!item.accepts(items.opt(i))) {
                    return false;
                }
            }
            return true;
        };
    }

    private static boolean wellFormed(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    /** Builds a message: its type, then pairs of field and value. */
    static JSONObject of(String type, Object... fields) {
        JSONObject message = object(fields);
        put(message, "t", type);
        return message;
    }

    static JSONObject object(Object... fields) {
        JSONObject object = new JSONObject();
        for (int i = 0; i < fields.length; i += 2) {
            put(object, (String) fields[i], fields[i + 1]);
        }
        return object;
    }

    static void put(JSONObject message, String field, Object value) {
        try {
            message.put(field, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(field, e); // only for a number that is not finite
        }
    }

    /** {@code message} when it is one of ours, null for a type only a newer version knows. */
    static JSONObject check(JSONObject message) throws Refused {
        if (!(message.opt("t") instanceof String type)) {
            throw new Refused("not a message");
        }
        Contract contract = MESSAGES.get(type);
        if (contract == null) {
            return null;
        }
        for (Map.Entry<String, Check> field : contract.required.entrySet()) {
            if (!field.getValue().accepts(message.opt(field.getKey()))) {
                throw new Refused(type + ": " + field.getKey());
            }
        }
        for (Map.Entry<String, Check> field : contract.optional.entrySet()) {
            if (message.has(field.getKey()) && !field.getValue().accepts(message.opt(field.getKey()))) {
                throw new Refused(type + ": " + field.getKey());
            }
        }
        return message;
    }

    static byte[] encode(JSONObject message) {
        byte[] body = message.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_FRAME) {
            throw new IllegalArgumentException("message too long");
        }
        return ByteBuffer.allocate(4 + body.length).putInt(body.length).put(body).array();
    }

    static int frameLength(int length) throws Refused {
        if (length < 2 || length > MAX_FRAME) {
            throw new Refused("frame length");
        }
        return length;
    }

    /** One frame's message; null when a newer version's type is to be ignored. */
    static JSONObject decode(byte[] body) throws Refused {
        return check(parse(body));
    }

    private static JSONObject parse(byte[] body) throws Refused {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            checkShape(text);
            JSONTokener tokener = new JSONTokener(text);
            if (tokener.nextValue() instanceof JSONObject message && tokener.nextClean() == 0) {
                return message;
            }
        } catch (CharacterCodingException | JSONException e) {
            throw new Refused("not JSON");
        }
        throw new Refused("not a message");
    }

    /**
     * The platform's parser recurses once per level and would run out of stack. It also takes comments,
     * other quotes and bare words, where the brackets counted here would not be the ones it follows.
     */
    private static void checkShape(String text) throws Refused {
        int depth = 0;
        boolean quoted = false, word = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    quoted = false;
                }
                continue;
            }
            boolean inWord = c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '+' || c == '.' || c == 'E';
            if (c == '"' && !word) {
                quoted = true;
            } else if (c == '{' || c == '[') {
                if (++depth > MAX_DEPTH) {
                    throw new Refused("nested too deeply");
                }
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (!inWord && ",: \t\r\n".indexOf(c) < 0) {
                throw new Refused("not JSON");
            }
            word = inWord;
        }
    }

    /** The version both speak, or 0 when one side is too old for the other. */
    static int commonVersion(long theirs, long theirOldest) {
        long version = Math.min(VERSION, theirs);
        return version >= Math.max(OLDEST_VERSION, theirOldest) ? (int) version : 0;
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Android version has it
        }
    }

    /** A device is its key: the SHA-256 of its certificate (DER). */
    static String deviceId(byte[] certificate) {
        StringBuilder id = new StringBuilder(64);
        for (byte b : sha256(certificate)) {
            id.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return id.toString();
    }

    /** Six digits both people see while they trust each other's devices. */
    static String safetyCode(String one, String other) {
        boolean ordered = one.compareTo(other) < 0;
        String pair = "brp-players-pair:" + (ordered ? one : other) + ":" + (ordered ? other : one);
        long number = ByteBuffer.wrap(sha256(pair.getBytes(StandardCharsets.US_ASCII))).getInt() & 0xFFFFFFFFL;
        int code = (int) (number % 1_000_000);
        return String.format(Locale.ROOT, "%03d %03d", code / 1000, code % 1000);
    }

    /** Whether this side makes the WebRTC offer. */
    static boolean offers(long myRank, String myId, long theirRank, String theirId) {
        return myRank == theirRank ? myId.compareTo(theirId) < 0 : myRank > theirRank;
    }

    /** Two people called each other at the same moment: whose call stays. */
    static boolean keepsOwnCall(String myId, String theirId) {
        return myId.compareTo(theirId) < 0;
    }

    private static boolean space(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static String strip(String text) {
        int start = 0, end = text.length();
        while (start < end && space(text.charAt(start))) {
            start++;
        }
        while (end > start && space(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    /** Control characters and those that change the direction of the text around them. */
    private static boolean hidden(int c) {
        return c < 0x20 && c != '\t' && c != '\n' || c == 0x7F || c >= 0x202A && c <= 0x202E || c >= 0x2066 && c <= 0x2069
                || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE;
    }

    private static String visible(String text) {
        StringBuilder kept = new StringBuilder(text.length());
        text.codePoints().filter(c -> !hidden(c)).forEach(kept::appendCodePoint);
        return kept.toString();
    }

    private static String first(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit ? text : text.substring(0, text.offsetByCodePoints(0, limit));
    }

    /** A name as shown: one line, no control or direction-changing characters. */
    public static String cleanName(String text) {
        StringBuilder line = new StringBuilder();
        boolean gap = false;
        String shown = visible(text);
        for (int i = 0; i < shown.length(); i++) {
            char c = shown.charAt(i);
            if (space(c)) {
                gap = line.length() > 0;
            } else {
                if (gap) {
                    line.append(' ');
                    gap = false;
                }
                line.append(c);
            }
        }
        return first(line.toString(), MAX_NAME);
    }

    public static String cleanText(String text) {
        return strip(visible(text.replace("\r\n", "\n")));
    }

    static boolean tooLong(String text) {
        return text.codePointCount(0, text.length()) > MAX_TEXT;
    }

    // Addresses: never a name, so that reading one asks no server.

    public record Address(InetAddress host, int port) {
        /** {@code host:port} or {@code [host]:port} on a private network, or null. */
        static Address of(String text) {
            int colon = text.lastIndexOf(':');
            if (colon < 1 || text.length() - colon > 6) {
                return null;
            }
            String host = text.substring(0, colon);
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            String digits = text.substring(colon + 1);
            if (!digits.matches("[0-9]{1,5}")) {
                return null;
            }
            int port = Integer.parseInt(digits);
            InetAddress address = privateHost(host);
            return address == null || port < 1 || port > 65535 ? null : new Address(address, port);
        }
    }

    static String joinAddress(String host, int port) {
        return host.contains(":") ? "[" + host + "]:" + port : host + ":" + port;
    }

    /** {@code host} when it is a literal address on a local or private network, else null. */
    static InetAddress privateHost(String host) {
        byte[] bytes = host.contains(":") ? ipv6(host) : IPV4.matcher(host).matches() ? ipv4(host) : null;
        return bytes != null && isPrivate(bytes) ? address(bytes) : null;
    }

    static boolean isPrivate(byte[] bytes) {
        int a = bytes[0] & 255, b = bytes[1] & 255;
        if (bytes.length == 4) {
            return a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b >> 4 == 1 || a == 169 && b == 254 || a == 100 && b >> 6 == 1;
        }
        boolean zeros = true;
        for (int i = 0; i < 10; i++) {
            zeros &= bytes[i] == 0;
        }
        if (zeros && bytes[10] == -1 && bytes[11] == -1) {
            return isPrivate(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
        }
        boolean loopback = zeros && bytes[15] == 1;
        for (int i = 10; i < 15; i++) {
            loopback &= bytes[i] == 0;
        }
        return loopback || a >> 1 == 0x7E || a == 0xFE && b >> 6 == 2;
    }

    private static InetAddress address(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e); // only for a length other than 4 or 16
        }
    }

    private static byte[] ipv4(String host) {
        String[] parts = host.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = (byte) Integer.parseInt(parts[i]);
        }
        return bytes;
    }

    private static byte[] ipv6(String host) {
        int gap = host.indexOf("::");
        if (gap >= 0 && host.indexOf("::", gap + 1) >= 0) {
            return null;
        }
        byte[] head = groups(gap < 0 ? host : host.substring(0, gap));
        byte[] tail = groups(gap < 0 ? "" : host.substring(gap + 2));
        if (head == null || tail == null || gap < 0 && head.length != 16 || head.length + tail.length > (gap < 0 ? 16 : 14)) {
            return null;
        }
        byte[] bytes = new byte[16];
        System.arraycopy(head, 0, bytes, 0, head.length);
        System.arraycopy(tail, 0, bytes, 16 - tail.length, tail.length);
        return bytes;
    }

    /** The bytes of colon-separated groups, of which the last may be an IPv4 address; null when one is wrong. */
    private static byte[] groups(String text) {
        if (text.isEmpty()) {
            return new byte[0];
        }
        String[] parts = text.split(":", -1);
        ByteBuffer bytes = ByteBuffer.allocate(parts.length * 2 + 2);
        for (int i = 0; i < parts.length; i++) {
            if (IPV6_GROUP.matcher(parts[i]).matches()) {
                bytes.putShort((short) Integer.parseInt(parts[i], 16));
            } else if (i == parts.length - 1 && IPV4.matcher(parts[i]).matches()) {
                bytes.put(ipv4(parts[i]));
            } else {
                return null;
            }
        }
        byte[] result = new byte[bytes.position()];
        bytes.flip();
        bytes.get(result);
        return result;
    }

    /** One use of trust, handed over by a channel the two people already have. */
    public record Invite(String id, String secret, String device, String name, List<String> addresses, long expires) {
        public static final String PREFIX = "brpplayers://invite/";

        public String toUri() {
            JSONObject payload = new JSONObject();
            put(payload, "v", VERSION);
            put(payload, "i", id);
            put(payload, "s", secret);
            put(payload, "k", device);
            put(payload, "n", name);
            put(payload, "a", new JSONArray(addresses));
            put(payload, "e", expires);
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(body);
        }

        public static Invite fromUri(String text) throws Refused {
            text = text.replaceAll("\\s", "");
            if (!text.startsWith(PREFIX) || text.length() > 4096) {
                throw new Refused("not an invitation");
            }
            JSONObject data;
            try {
                data = parse(Base64.getUrlDecoder().decode(text.substring(PREFIX.length())));
            } catch (IllegalArgumentException e) {
                throw new Refused("invitation is damaged");
            }
            if (!NUMBER.accepts(data.opt("v"))) {
                throw new Refused("invitation is damaged");
            }
            if (data.optLong("v") > VERSION) {
                throw new Newer();
            }
            if (!ITEM.accepts(data.opt("i")) || !text(64, false).accepts(data.opt("s")) || !DEVICE.accepts(data.opt("k"))
                    || !NAME.accepts(data.opt("n")) || !list(text(64, false), 16).accepts(data.opt("a")) || !NUMBER.accepts(data.opt("e"))) {
                throw new Refused("invitation is damaged");
            }
            List<String> addresses = reachable(data.optJSONArray("a"));
            if (addresses.isEmpty()) {
                throw new Refused("invitation has no usable address");
            }
            return new Invite(data.optString("i"), data.optString("s"), data.optString("k"), cleanName(data.optString("n")), addresses, data.optLong("e"));
        }
    }

    /** An invitation that only a newer version of this program understands. */
    public static final class Newer extends Refused {
        Newer() {
            super("newer invitation");
        }
    }

    /** The addresses of a message that this program may dial, each once. */
    static List<String> reachable(JSONArray addresses) {
        LinkedHashSet<String> kept = new LinkedHashSet<>();
        for (int i = 0; addresses != null && i < addresses.length(); i++) {
            String address = addresses.optString(i);
            if (Address.of(address) != null) {
                kept.add(address);
            }
        }
        return new ArrayList<>(kept);
    }
}
