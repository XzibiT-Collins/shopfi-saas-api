package com.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** LAUNCH-01 (PAY-02 AC3): the whitelist that decides what of a provider body may be stored. */
class GatewayResponseRedactorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String FULL = "{\"event\":\"charge.success\",\"data\":{\"id\":302961,\"domain\":\"live\",\"status\":\"success\","
            + "\"reference\":\"ref-abc\",\"amount\":10000,\"message\":\"call me on +233201234567\",\"gateway_response\":\"Successful\","
            + "\"paid_at\":\"2026-12-18T10:00:00.000Z\",\"created_at\":\"2026-12-18T09:59:00.000Z\",\"channel\":\"card\","
            + "\"currency\":\"GHS\",\"ip_address\":\"41.66.12.9\",\"fees\":150,\"requested_amount\":10000,"
            + "\"metadata\":{\"customer_name\":\"Kofi Boateng\",\"referrer\":\"https://shop.example/checkout?email=kofi%40mail.example\"},"
            + "\"fees_breakdown\":[{\"amount\":\"150\"}],\"log\":{\"history\":[{\"message\":\"kofi@mail.example typed card\"}]},"
            + "\"authorization\":{\"authorization_code\":\"AUTH_8dfhjjdt\",\"bin\":\"539983\",\"last4\":\"8381\",\"exp_month\":\"10\","
            + "\"exp_year\":\"2030\",\"card_type\":\"mastercard DEBIT\",\"bank\":\"Some Bank\",\"country_code\":\"GH\","
            + "\"brand\":\"mastercard\",\"reusable\":true,\"signature\":\"SIG_uSYN4fv1adlAuoij8QXh\",\"account_name\":\"KOFI BOATENG\"},"
            + "\"customer\":{\"id\":68324,\"first_name\":\"Kofi\",\"last_name\":\"Boateng\",\"email\":\"kofi@mail.example\","
            + "\"customer_code\":\"CUS_qo38as2hpsgk2r0\",\"phone\":\"+233201234567\",\"metadata\":{\"dob\":\"1990-01-01\"}},"
            + "\"plan\":{},\"subaccount\":{},\"source\":{\"ip\":\"41.66.12.9\"}}}";

    private static JsonNode reduced(String raw) throws Exception {
        return JSON.readTree(GatewayResponseRedactor.redact(raw));
    }

    private static List<String> keys(JsonNode n) {
        List<String> out = new ArrayList<>();
        Iterator<String> it = n.fieldNames();
        it.forEachRemaining(out::add);
        return out;
    }

    @Test
    void personalAndCardData_neverSurvive() {
        String out = GatewayResponseRedactor.redact(FULL);
        for (String pii : List.of("kofi", "Kofi", "Boateng", "BOATENG", "+233201234567", "41.66.12.9", "539983",
                "AUTH_8dfhjjdt", "SIG_uSYN4fv1adlAuoij8QXh", "CUS_qo38as2hpsgk2r0", "Some Bank", "1990-01-01", "exp_",
                "customer", "metadata", "authorization", "ip_address", "log", "history", "source")) {
            assertThat(out).as(pii).doesNotContain(pii);
        }
    }

    @Test
    void neededAndUsefulFields_survive_withTheMarker() throws Exception {
        JsonNode n = reduced(FULL);
        assertThat(n.get("_redacted").asInt()).isEqualTo(1);
        assertThat(n.get("event").asText()).isEqualTo("charge.success");
        assertThat(n.get("id").asLong()).isEqualTo(302961);
        assertThat(n.get("domain").asText()).isEqualTo("live");
        assertThat(n.get("reference").asText()).isEqualTo("ref-abc");
        assertThat(n.get("status").asText()).isEqualTo("success");
        assertThat(n.get("amount").asLong()).isEqualTo(10000);
        assertThat(n.get("requested_amount").asLong()).isEqualTo(10000);
        assertThat(n.get("currency").asText()).isEqualTo("GHS");
        assertThat(n.get("channel").asText()).isEqualTo("card");
        assertThat(n.get("gateway_response").asText()).isEqualTo("Successful");
        assertThat(n.get("paid_at").asText()).isEqualTo("2026-12-18T10:00:00.000Z");
        assertThat(n.get("created_at").asText()).isEqualTo("2026-12-18T09:59:00.000Z");
        assertThat(n.get("fees").asInt()).isEqualTo(150);
        assertThat(n.get("card")).isNotNull();
        assertThat(keys(n.get("card"))).containsExactlyInAnyOrder("brand", "last4");
        assertThat(n.at("/card/brand").asText()).isEqualTo("mastercard");
        assertThat(n.at("/card/last4").asText()).isEqualTo("8381");
    }

    @Test
    void unknownKeys_areDropped_includingFutureProviderFields() throws Exception {
        JsonNode n = reduced("{\"data\":{\"reference\":\"r1\",\"new_field\":\"x\",\"customer_email\":\"a@b.example\","
                + "\"email\":\"a@b.example\",\"phone\":\"123\",\"message\":\"free text\"},\"extra_root\":1}");
        assertThat(keys(n)).containsExactlyInAnyOrder("_redacted", "reference");
    }

    @Test
    void onlyScalarsOfTheRightTypeAreCopied() throws Exception {
        JsonNode n = reduced("{\"reference\":{\"nested\":\"a@b.example\"},\"status\":[\"x\"],\"amount\":\"100\","
                + "\"currency\":\"GHS\",\"authorization\":{\"last4\":\"12ab\",\"brand\":{\"x\":1}}}");
        assertThat(keys(n)).containsExactlyInAnyOrder("_redacted", "currency");
    }

    @Test
    void bareTransaction_theVerifyAnswer_isAccepted() throws Exception {
        JsonNode n = reduced("{\"status\":\"failed\",\"reference\":\"r2\",\"amount\":500,\"currency\":\"GHS\",\"channel\":\"card\","
                + "\"gateway_response\":\"Declined\"}");
        assertThat(n.get("status").asText()).isEqualTo("failed");
        assertThat(n.get("gateway_response").asText()).isEqualTo("Declined");
        assertThat(n.get("event")).isNull();
    }

    @Test
    void longText_isClipped() throws Exception {
        JsonNode n = reduced("{\"gateway_response\":\"" + "x".repeat(500) + "\"}");
        assertThat(n.get("gateway_response").asText()).hasSize(120);
    }

    @Test
    void malformedOrNonObjectInput_becomesTheMarkerOnly_neverTheRawText() throws Exception {
        for (String bad : List.of("{not json kofi@mail.example", "[1,2,3]", "\"kofi@mail.example\"", "42", "null")) {
            String out = GatewayResponseRedactor.redact(bad);
            assertThat(out).as(bad).isEqualTo("{\"_redacted\":1}");
        }
    }

    @Test
    void nullOrBlank_staysNull() {
        assertThat(GatewayResponseRedactor.redact(null)).isNull();
        assertThat(GatewayResponseRedactor.redact("  ")).isNull();
    }

    @Test
    void redactionIsIdempotent_andTheMarkerIsRecognised() {
        String once = GatewayResponseRedactor.redact(FULL);
        assertThat(GatewayResponseRedactor.redact(once)).isEqualTo(once);
        assertThat(GatewayResponseRedactor.isRedacted(once)).isTrue();
        assertThat(GatewayResponseRedactor.isRedacted(FULL)).isFalse();
        assertThat(GatewayResponseRedactor.isRedacted("{bad")).isFalse();
    }

    @Test
    void aForgedMarkerDoesNotSmuggleData() throws Exception {
        // a body that claims to be reduced is still whitelisted key by key
        JsonNode n = reduced("{\"_redacted\":1,\"reference\":\"r3\",\"customer\":{\"email\":\"a@b.example\"},"
                + "\"card\":{\"brand\":\"visa\",\"last4\":\"1234\",\"bin\":\"408408\"},\"ip_address\":\"1.2.3.4\"}");
        assertThat(keys(n)).containsExactlyInAnyOrder("_redacted", "reference", "card");
        assertThat(keys(n.get("card"))).containsExactlyInAnyOrder("brand", "last4");
    }
}
