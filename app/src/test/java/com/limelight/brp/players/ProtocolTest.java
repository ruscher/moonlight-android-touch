package com.limelight.brp.players;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/** The contract shared with the Linux application, from the vectors both programs run. */
public class ProtocolTest {
    private static final JSONObject VECTORS = vectors();

    private static JSONObject vectors() {
        try (InputStream file = ProtocolTest.class.getResourceAsStream("/players-protocol.json")) {
            return new JSONObject(new String(Objects.requireNonNull(file).readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new AssertionError(e);
        }
    }

    private static List<JSONObject> cases(String name) throws JSONException {
        List<JSONObject> cases = new ArrayList<>();
        JSONArray array = VECTORS.getJSONArray(name);
        for (int i = 0; i < array.length(); i++) {
            cases.add(array.getJSONObject(i));
        }
        return cases;
    }

    private static List<String> strings(JSONArray array) throws JSONException {
        List<String> strings = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            strings.add(array.getString(i));
        }
        return strings;
    }

    /** The same text for the same content, whatever the order of the fields. */
    private static String sorted(Object value) throws JSONException {
        if (value instanceof JSONObject object) {
            TreeMap<String, String> fields = new TreeMap<>();
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) {
                String key = keys.next();
                fields.put(key, sorted(object.get(key)));
            }
            return fields.toString();
        }
        if (value instanceof JSONArray array) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                items.add(sorted(array.get(i)));
            }
            return items.toString();
        }
        return JSONObject.wrap(value) + ":" + (value instanceof Number ? "number" : value.getClass().getSimpleName());
    }

    private static byte[] body(Object json) {
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void everyMessageSurvivesTheWire() throws Exception {
        for (JSONObject message : cases("valid")) {
            byte[] frame = Protocol.encode(message);
            int length = (frame[0] & 255) << 24 | (frame[1] & 255) << 16 | (frame[2] & 255) << 8 | frame[3] & 255;
            assertEquals(frame.length - 4, Protocol.frameLength(length));
            JSONObject back = Protocol.decode(java.util.Arrays.copyOfRange(frame, 4, frame.length));
            assertNotNull(message.toString(), back);
            assertEquals(sorted(message), sorted(back));
        }
    }

    @Test
    public void malformedMessagesAreRefused() throws Exception {
        for (JSONObject example : cases("invalid")) {
            assertThrows(example.getString("why"), Protocol.Refused.class, () -> Protocol.decode(body(example.get("message"))));
        }
    }

    @Test
    public void whatOnlyANewerVersionKnowsIsSkipped() throws Exception {
        for (JSONObject message : cases("unknown_types")) {
            assertNull(Protocol.decode(body(message)));
        }
    }

    @Test
    public void damagedFramesAreRefused() throws Exception {
        List<byte[]> bodies = new ArrayList<>();
        for (String text : strings(VECTORS.getJSONArray("bad_json"))) {
            bodies.add(text.getBytes(StandardCharsets.UTF_8));
        }
        // What a lenient parser would take, and another one count differently.
        for (String text : new String[]{"{'t':'ping'}", "{\"t\":\"ping\"/**/}", "{\"t\":\"ping\"}//", "{\"t\":\"ping\"#\n}", "{\"t\"=\"ping\"}", "{\"t\":\"ping\";\"a\":1}"}) {
            bodies.add(text.getBytes(StandardCharsets.UTF_8));
        }
        bodies.add(new byte[]{-1, -2});
        bodies.add("[".repeat(100_000).getBytes(StandardCharsets.UTF_8));
        bodies.add(("{\"t\":\"group.invite\",\"id\":\"" + "0".repeat(32) + "\",\"name\":\"\\ud800\"}").getBytes(StandardCharsets.UTF_8));
        for (byte[] body : bodies) {
            assertThrows(new String(body, 0, Math.min(40, body.length), StandardCharsets.UTF_8), Protocol.Refused.class, () -> Protocol.decode(body));
        }
        for (int length : new int[]{0, 0x20001, -1}) {
            assertThrows(Protocol.Refused.class, () -> Protocol.frameLength(length));
        }
    }

    @Test
    public void bothSidesComputeTheSameAnswers() throws Exception {
        JSONObject certificate = VECTORS.getJSONObject("certificate");
        assertEquals(certificate.getString("device"), Protocol.deviceId(Base64.getDecoder().decode(certificate.getString("base64"))));
        for (JSONObject each : cases("safety_codes")) {
            assertEquals(each.getString("code"), Protocol.safetyCode(each.getString("one"), each.getString("other")));
        }
        for (JSONObject each : cases("versions")) {
            assertEquals(each.toString(), each.isNull("common") ? 0 : each.getInt("common"), Protocol.commonVersion(each.getLong("theirs"), each.getLong("oldest")));
        }
        for (JSONObject each : cases("offers")) {
            assertEquals(each.getBoolean("offers"), Protocol.offers(each.getLong("my_rank"), each.getString("my_id"), each.getLong("their_rank"), each.getString("their_id")));
        }
        for (JSONObject each : cases("names")) {
            assertEquals(each.getString("clean"), Protocol.cleanName(each.getString("from")));
        }
        for (JSONObject each : cases("texts")) {
            assertEquals(each.getString("clean"), Protocol.cleanText(each.getString("from")));
        }
    }

    @Test
    public void invitationsRoundTripAndDamagedOnesAreRefused() throws Exception {
        JSONObject known = VECTORS.getJSONObject("invites");
        String uri = known.getString("uri");
        Protocol.Invite invite = Protocol.Invite.fromUri(uri);
        assertEquals(new Protocol.Invite(known.getString("id"), known.getString("secret"), known.getString("device"), known.getString("name"),
                strings(known.getJSONArray("addresses")), known.getLong("expires")), invite);
        assertEquals(invite, Protocol.Invite.fromUri(invite.toUri()));
        // Pasted from a message that broke the line.
        assertEquals(invite, Protocol.Invite.fromUri(uri.substring(0, 40) + "\n " + uri.substring(40)));
        List<String> refused = strings(known.getJSONArray("refused"));
        refused.add(uri.substring(0, uri.length() - 9));
        refused.add("x".repeat(5000));
        for (String text : refused) {
            assertThrows(text, Protocol.Refused.class, () -> Protocol.Invite.fromUri(text));
        }
    }

    @Test
    public void onlyPrivateAddressesAreDialed() throws Exception {
        JSONObject addresses = VECTORS.getJSONObject("addresses");
        for (String address : strings(addresses.getJSONArray("accepted"))) {
            assertNotNull(address, Protocol.Address.of(address));
        }
        for (String address : strings(addresses.getJSONArray("refused"))) {
            assertNull(address, Protocol.Address.of(address));
        }
    }
}
