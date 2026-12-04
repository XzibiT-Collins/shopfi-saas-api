package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SIGNUP-RESUME-01 (onboarding.md 3, 3c, 3d): an e-mail with an unfinished signup is resumed with an e-mailed code instead of the old
 * 24 h "already registered" lock-out; "Start over" abandons the signup with a proof; a never verified signup holds its slug and e-mail
 * for 60 min only. Real controller, real PostgreSQL, the real card step against the fake Paystack where it applies.
 */
class SignupResumeIntegrationTest extends AbstractCardIntegrationTest {

    private static final AtomicInteger IP = new AtomicInteger();
    private static final String NEW_PASSWORD = "Brand-New-Pass-7";

    private static org.springframework.test.web.servlet.request.RequestPostProcessor nextIp() {
        int n = IP.incrementAndGet();
        return ip("10.31." + (n / 250) % 250 + "." + (n % 250 + 1));
    }

    private ObjectNode signupBody(Signup s) {
        ObjectNode o = JSON.createObjectNode();
        o.put("slug", s.slug()).put("displayName", "Shop " + s.slug()).put("ownerEmail", s.email()).put("ownerFullName", "Owner")
                .put("password", PASSWORD);
        return o;
    }

    private MockHttpServletResponse post(String path, JsonNode body) throws Exception {
        return call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(ONB + path).with(nextIp())
                .contentType("application/json").content(body.toString()));
    }

    private MockHttpServletResponse signupRaw(ObjectNode body) throws Exception {
        return post("/signup", body);
    }

    /** A fresh signup (201); returns its signupToken. The code is then the known "123456". */
    private String fresh(Signup s) throws Exception {
        MockHttpServletResponse r = signupRaw(signupBody(s));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(201);
        knownOtp(s.slug());
        return body(r).at("/data/signupToken").asText();
    }

    private MockHttpServletResponse resume(ObjectNode details, String otp) throws Exception {
        return post("/resume", details.deepCopy().put("otp", otp));
    }

    private MockHttpServletResponse abandon(String email, String proof, String value) throws Exception {
        ObjectNode o = JSON.createObjectNode().put("email", email);
        if (proof != null) {
            o.put(proof, value);
        }
        return post("/abandon", o);
    }

    private static long tenants(String email) {
        return scalar("SELECT count(*) FROM master.tenants WHERE owner_email = ?", email);
    }

    private static String row(String email) {
        return string("SELECT t.slug || '|' || t.display_name || '|' || t.plan_id || '|' || t.signup_interval || '|' || s.owner_full_name "
                + "|| '|' || s.password_hash || '|' || coalesce(s.verified_at::text, '-') FROM master.tenants t "
                + "JOIN master.tenant_signups s ON s.tenant_id = t.id WHERE t.owner_email = ?", email);
    }

    private static String otpHash(String email) {
        return string("SELECT s.otp_hash FROM master.tenant_signups s JOIN master.tenants t ON t.id = s.tenant_id WHERE t.owner_email = ?", email);
    }

    private static void assertCode(MockHttpServletResponse r, int status, String code) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
        assertThat(body(r).at("/data/code").asText()).as(r.getContentAsString()).isEqualTo(code);
    }

    private static void assertGeneric400(MockHttpServletResponse r, String description) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(400);
        assertThat(body(r).get("description").asText()).isEqualTo(description);
        assertThat(body(r).get("data").isNull()).isTrue();
    }

    private static final String BAD_CODE = "Invalid or expired verification code";
    private static final String BAD_PROOF = "Invalid or expired code or token";

    private ObjectNode changedDetails(Signup s, String newSlug) {
        return signupBody(s).put("slug", newSlug).put("displayName", "Renamed Shop").put("ownerFullName", "Ada Newname")
                .put("password", NEW_PASSWORD).put("plan", "growth").put("interval", "annual");
    }

    private void awaitAdminPassword(String slug, String email, String password) throws Exception {
        awaitActive(slug);
        String hash = string("SELECT password FROM tenant_" + slug.replace('-', '_') + ".users WHERE email = ?", email);
        assertThat(hash).as("the admin of " + slug).isNotNull();
        assertThat(encoder.matches(password, hash)).as("the admin password is the one sent with /resume").isTrue();
    }

    // ------------------------------------------------------------------------------------------ AC1 + AC2: never verified

    @Test
    void unverifiedSignup_signupAgainAnswersResumeRequired_changesNothingButTheCode_thenTheCorrectCodeAppliesTheNewDetails() throws Exception {
        Signup s = newSignup();
        String token = fresh(s);
        assertThat(token).matches("^sst_[A-Za-z0-9_-]{32}$");
        String before = row(s.email());
        String codeBefore = otpHash(s.email());

        // AC1: the same e-mail again (other details) is not a 409: 200 RESUME_REQUIRED, a fresh code, nothing else changes
        String newSlug = s.slug() + "-x";
        MockHttpServletResponse again = signupRaw(changedDetails(s, newSlug));
        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
        JsonNode b = body(again);
        assertThat(b.get("description").asText())
                .isEqualTo("You've already started setting up a shop with this email. Enter the code we sent to continue.");
        assertThat(b.get("data")).isEqualTo(JSON.readTree("{\"slug\":\"" + newSlug + "\",\"status\":\"PENDING\",\"phase\":\"RESUME_REQUIRED\"}"));
        assertThat(again.getContentAsString()).doesNotContain(s.email()).doesNotContain(s.slug() + "\"");
        assertThat(row(s.email())).as("stored details unchanged until the code is verified").isEqualTo(before);
        assertThat(otpHash(s.email())).as("a fresh code replaced the old one").isNotEqualTo(codeBefore);
        assertThat(scalar("SELECT resend_count FROM master.tenant_signups s JOIN master.tenants t ON t.id = s.tenant_id WHERE t.owner_email = ?",
                s.email())).as("counted as a resend").isEqualTo(1);
        assertThat(tenants(s.email())).isEqualTo(1);
        // the old code stopped working
        assertGeneric400(resume(changedDetails(s, newSlug), "123456"), BAD_CODE);
        assertThat(row(s.email())).isEqualTo(before);

        // AC2: the correct code applies every detail sent with /resume to the SAME row, then provisioning (no card step: billing off)
        long id = tenantIdOf(s.slug());
        String otp = knownOtp(s.slug());
        MockHttpServletResponse ok = resume(changedDetails(s, newSlug), otp);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(202);
        assertThat(body(ok)).isEqualTo(JSON.readTree("{\"description\":\"Provisioning started\",\"data\":{\"slug\":\"" + newSlug
                + "\",\"status\":\"PROVISIONING\"}}"));
        assertThat(tenantIdOf(newSlug)).as("updated in place, never duplicated").isEqualTo(id);
        assertThat(tenants(s.email())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.tenants WHERE slug = ?", s.slug())).as("the old slug is free").isZero();
        assertThat(string("SELECT display_name || '|' || schema_name || '|' || signup_interval FROM master.tenants WHERE id = ?", id))
                .isEqualTo("Renamed Shop|tenant_" + newSlug.replace('-', '_') + "|ANNUAL");
        assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", id))
                .isEqualTo(scalar("SELECT id FROM master.plans WHERE code = 'GROWTH'"));
        awaitAdminPassword(newSlug, s.email(), NEW_PASSWORD);
        assertThat(string("SELECT u.full_name FROM tenant_" + newSlug.replace('-', '_') + ".users u WHERE u.email = ?", s.email()))
                .isEqualTo("Ada Newname");
        // the code is single use, and the shop is finished: the e-mail is now refused with the stable code (AC5)
        assertGeneric400(resume(changedDetails(s, newSlug), otp), BAD_CODE);
        assertCode(signupRaw(signupBody(s).put("slug", s.slug() + "-y")), 409, "SIGNUP_EMAIL_REGISTERED");
    }

    @Test
    void resumeRequired_isTheSameAnswerWhetherOrNotACodeWentOut_andTheResendCapStillApplies() throws Exception {
        Signup s = newSignup();
        fresh(s);
        String first = null;
        for (int i = 1; i <= 4; i++) { // max-resends 3 (cooldown 0 in this harness): the 4th issues nothing, same body
            String codeBefore = otpHash(s.email());
            MockHttpServletResponse r = signupRaw(signupBody(s));
            assertThat(r.getStatus()).isEqualTo(200);
            first = first == null ? r.getContentAsString() : first;
            assertThat(r.getContentAsString()).isEqualTo(first);
            if (i <= 3) {
                assertThat(otpHash(s.email())).as("trigger " + i + " sends a code").isNotEqualTo(codeBefore);
            } else {
                assertThat(otpHash(s.email())).as("the resend cap holds across resume triggers").isEqualTo(codeBefore);
            }
        }
    }

    // ------------------------------------------------------------------------------------------ AC2: verified, waiting for the card

    @Test
    void verifiedAwaitingCard_resumeOpensANewCardSession_withTheNewDetails_andTheOldTokenDies() throws Exception {
        enableBilling();
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        String oldToken = v.get("cardSetupToken").asText();
        long id = tenantIdOf(s.slug());
        String tokenHashBefore = string("SELECT token_hash FROM master.billing_card_setups WHERE tenant_id = ?", id);

        MockHttpServletResponse again = signupRaw(signupBody(s));
        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
        assertThat(body(again).at("/data/phase").asText()).isEqualTo("RESUME_REQUIRED");
        assertThat(string("SELECT token_hash FROM master.billing_card_setups WHERE tenant_id = ?", id))
                .as("nothing changes before the code: the card token is untouched").isEqualTo(tokenHashBefore);
        assertThat(string("SELECT verified_at::text FROM master.tenant_signups WHERE tenant_id = ?", id)).isNotNull();

        String newSlug = s.slug() + "-c";
        MockHttpServletResponse ok = resume(changedDetails(s, newSlug), knownOtp(s.slug()));
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(202);
        JsonNode d = body(ok).get("data");
        assertThat(d.get("slug").asText()).isEqualTo(newSlug);
        assertThat(d.get("phase").asText()).isEqualTo("AWAITING_CARD");
        assertThat(d.get("cardRequired").asBoolean()).isTrue();
        String newToken = d.get("cardSetupToken").asText();
        assertThat(newToken).startsWith("cst_").isNotEqualTo(oldToken);
        assertThat(d.at("/cardSetup/plan/code").asText()).as("the plan sent with /resume").isEqualTo("GROWTH");
        assertThat(d.at("/cardSetup/interval").asText()).isEqualTo("ANNUAL");
        assertThat(body(ok).get("description").asText()).startsWith("Card required to start the");
        assertThat(tenantIdOf(newSlug)).isEqualTo(id);
        assertThat(tenants(s.email())).isEqualTo(1);
        // the old card session is dead, the new one works end to end
        assertThat(initialize(newSlug, oldToken).getStatus()).isEqualTo(404);
        Signup renamed = new Signup(newSlug, s.email());
        MockHttpServletResponse cb = callback(checkout(renamed, newToken, FakeCard.SUCCESS), newToken);
        assertThat(cb.getStatus()).as(cb.getContentAsString()).isEqualTo(200);
        awaitAdminPassword(newSlug, s.email(), NEW_PASSWORD);
        assertThat(sub(id, "billing_interval")).isEqualTo("ANNUAL");
    }

    // ------------------------------------------------------------------------------------------ wrong code, lockout, brute force

    @Test
    void wrongCodes_onResumeVerifyAndAbandon_shareOneCounterAndOneLock_andTheLockedSignupGetsNoNewCode() throws Exception {
        Signup s = newSignup();
        fresh(s);
        assertThat(signupRaw(signupBody(s)).getStatus()).isEqualTo(200);
        String otp = knownOtp(s.slug());
        String before = row(s.email());
        assertGeneric400(resume(changedDetails(s, s.slug()), "000000"), BAD_CODE);
        assertGeneric400(resume(changedDetails(s, s.slug()), "000001"), BAD_CODE);
        assertThat(verifyOtp(s, "000002").getStatus()).isEqualTo(400);
        assertThat(verifyOtp(s, "000003").getStatus()).isEqualTo(400);
        assertGeneric400(abandon(s.email(), "otp", "000004"), BAD_PROOF);
        // 5 wrong codes across three endpoints: locked everywhere, even for the correct code
        for (MockHttpServletResponse r : List.of(resume(changedDetails(s, s.slug()), otp), verifyOtp(s, otp), abandon(s.email(), "otp", otp))) {
            assertCode(r, 429, "OTP_LOCKED");
            assertThat(Long.parseLong(r.getHeader("Retry-After"))).isBetween(1L, 15 * 60 + 1L);
        }
        String code = otpHash(s.email());
        assertThat(signupRaw(signupBody(s)).getStatus()).as("still the resume answer").isEqualTo(200);
        assertThat(otpHash(s.email())).as("no code while locked, the lock is not lifted").isEqualTo(code);
        assertThat(scalar("SELECT failed_attempts FROM master.tenant_signups WHERE tenant_id = ?", tenantIdOf(s.slug()))).isEqualTo(5);
        assertThat(row(s.email())).as("nothing applied").isEqualTo(before);
        assertThat(tenants(s.email())).isEqualTo(1);
    }

    @Test
    void resume_withoutAnUnfinishedSignup_orWithBadInput_answersWithoutTouchingAnything() throws Exception {
        Signup ghost = newSignup();
        assertGeneric400(resume(signupBody(ghost), "123456"), BAD_CODE);
        Signup s = newSignup();
        fresh(s);
        String before = row(s.email());
        // input errors come first and never consume the code or count an attempt
        assertThat(resume(signupBody(s).put("password", "short"), "123456").getStatus()).isEqualTo(400);
        assertThat(resume(signupBody(s).put("slug", "admin"), "123456").getStatus()).isEqualTo(400);
        assertCode(resume(signupBody(s).put("interval", "WEEKLY"), "123456"), 400, "SIGNUP_INTERVAL_INVALID");
        assertCode(resume(signupBody(s).put("plan", "PLATINUM"), "123456"), 400, "SIGNUP_PLAN_UNAVAILABLE");
        assertThat(post("/resume", signupBody(s)).getStatus()).as("otp is required").isEqualTo(400);
        assertThat(row(s.email())).isEqualTo(before);
        assertThat(scalar("SELECT failed_attempts FROM master.tenant_signups WHERE tenant_id = ?", tenantIdOf(s.slug()))).isZero();
        // the code is still good after the plan refusal (rolled back with the transaction)
        assertThat(resume(signupBody(s), "123456").getStatus()).isEqualTo(202);
    }

    // ------------------------------------------------------------------------------------------ slug conflict on resume

    @Test
    void slugTakenOnResume_is409_theCodeIsNotUsedUp_andAnotherSlugThenWorks_aStaleSquatIsPurged() throws Exception {
        Signup holder = newSignup();
        fresh(holder); // a live (fresh) signup of someone else holds this slug
        Signup s = newSignup();
        fresh(s);
        // the signup trigger refuses the taken slug at once (no code sent)
        String code = otpHash(s.email());
        assertCode(signupRaw(signupBody(s).put("slug", holder.slug())), 409, "SIGNUP_SLUG_TAKEN");
        assertThat(otpHash(s.email())).isEqualTo(code);
        // with the correct code: 409, nothing applied, the code still works
        String before = row(s.email());
        assertCode(resume(signupBody(s).put("slug", holder.slug()), knownOtp(s.slug())), 409, "SIGNUP_SLUG_TAKEN");
        assertThat(row(s.email())).isEqualTo(before);
        assertThat(scalar("SELECT failed_attempts FROM master.tenant_signups WHERE tenant_id = ?", tenantIdOf(s.slug()))).isZero();
        // the holder's signup is never verified; once it is older than 60 min the resume purges it and takes the slug
        exec("UPDATE master.tenants SET created_at = now() - interval '61 minutes' WHERE slug = ?", holder.slug());
        MockHttpServletResponse ok = resume(signupBody(s).put("slug", holder.slug()), "123456");
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(202);
        assertThat(string("SELECT owner_email FROM master.tenants WHERE slug = ?", holder.slug())).isEqualTo(s.email());
        assertThat(tenants(holder.email())).as("the stale squat was purged").isZero();
        assertThat(tenants(s.email())).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ AC3 abandon

    @Test
    void abandon_withTheSignupToken_freesEmailAndSlugAtOnce_andBadProofsDeleteNothing() throws Exception {
        Signup s = newSignup();
        String token = fresh(s);
        Signup other = newSignup();
        String otherToken = fresh(other);

        MockHttpServletResponse none = abandon(s.email(), null, null);
        assertGeneric400(none, "Send exactly one of otp, signupToken or cardSetupToken");
        ObjectNode two = JSON.createObjectNode().put("email", s.email()).put("signupToken", token).put("otp", "123456");
        assertGeneric400(post("/abandon", two), "Send exactly one of otp, signupToken or cardSetupToken");
        assertThat(post("/abandon", JSON.createObjectNode().put("signupToken", token)).getStatus()).as("e-mail required").isEqualTo(400);
        // wrong token, another signup's token, a malformed one, an unknown e-mail: the same 400, nothing deleted
        MockHttpServletResponse wrong = abandon(s.email(), "signupToken", "sst_" + "A".repeat(32));
        assertGeneric400(wrong, BAD_PROOF);
        for (MockHttpServletResponse r : List.of(abandon(s.email(), "signupToken", otherToken), abandon(s.email(), "signupToken", "nope"),
                abandon("nobody@resume.test", "signupToken", token), abandon(s.email(), "cardSetupToken", "cst_" + "B".repeat(32)))) {
            assertThat(r.getContentAsString()).isEqualTo(wrong.getContentAsString());
        }
        assertThat(tenants(s.email())).isEqualTo(1);
        assertThat(tenants(other.email())).isEqualTo(1);

        MockHttpServletResponse ok = abandon(s.email(), "signupToken", token);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok)).isEqualTo(JSON.readTree("{\"description\":\"Signup cancelled. You can start again.\",\"data\":null}"));
        assertThat(tenants(s.email())).isZero();
        assertThat(scalar("SELECT count(*) FROM master.tenant_signups s WHERE NOT EXISTS (SELECT 1 FROM master.tenants t WHERE t.id = s.tenant_id)")).isZero();
        // e-mail AND slug free at once: a brand new signup with both is 201 (not RESUME_REQUIRED)
        assertThat(signupRaw(signupBody(s)).getStatus()).isEqualTo(201);
        // the token is single use
        assertGeneric400(abandon(s.email(), "signupToken", token), BAD_PROOF);
    }

    @Test
    void abandon_withTheCode_orTheCardToken_deletesTheSignupAndItsCardSession_theSignupTokenDiesAtVerify() throws Exception {
        Signup a = newSignup();
        fresh(a);
        assertThat(signupRaw(signupBody(a)).getStatus()).isEqualTo(200); // on the RESUME_REQUIRED screen: the code is the proof
        MockHttpServletResponse byCode = abandon(a.email(), "otp", knownOtp(a.slug()));
        assertThat(byCode.getStatus()).as(byCode.getContentAsString()).isEqualTo(200);
        assertThat(tenants(a.email())).isZero();

        enableBilling();
        Signup c = newSignup();
        MockHttpServletResponse created = signupRaw(signupBody(c));
        String signupToken = body(created).at("/data/signupToken").asText();
        MockHttpServletResponse v = verifyOtp(c, knownOtp(c.slug()));
        assertThat(v.getStatus()).isEqualTo(202);
        String cardToken = body(v).at("/data/cardSetupToken").asText();
        long id = tenantIdOf(c.slug());
        assertGeneric400(abandon(c.email(), "signupToken", signupToken), BAD_PROOF); // dead once the code was verified
        assertGeneric400(abandon(c.email(), "otp", "123456"), BAD_PROOF); // the code was burned by the verify
        MockHttpServletResponse byCard = abandon(c.email(), "cardSetupToken", cardToken);
        assertThat(byCard.getStatus()).as(byCard.getContentAsString()).isEqualTo(200);
        assertThat(tenants(c.email())).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_card_setups WHERE tenant_id = ?", id)).as("card session gone").isZero();
        assertThat(signupRaw(signupBody(c)).getStatus()).isEqualTo(201);
    }

    @Test
    void abandon_withAnExpiredCardToken_isRefused_theCodeStillWorks() throws Exception {
        enableBilling();
        Signup c = newSignup();
        String cardToken = signupAndVerify(c).get("cardSetupToken").asText();
        exec("UPDATE master.billing_card_setups SET token_expires_at = now() - interval '1 second' WHERE tenant_id = ?", tenantIdOf(c.slug()));
        assertGeneric400(abandon(c.email(), "cardSetupToken", cardToken), BAD_PROOF);
        assertThat(tenants(c.email())).isEqualTo(1);
        assertThat(signupRaw(signupBody(c)).getStatus()).isEqualTo(200); // a fresh code for the verified signup
        assertThat(abandon(c.email(), "otp", knownOtp(c.slug())).getStatus()).isEqualTo(200);
        assertThat(tenants(c.email())).isZero();
    }

    @Test
    void abandon_afterProvisioningStarted_is409_withAValidProof_andNothingIsDeleted() throws Exception {
        enableBilling();
        Signup c = newSignup();
        String cardToken = signupAndVerify(c).get("cardSetupToken").asText();
        MockHttpServletResponse cb = callback(checkout(c, cardToken, FakeCard.SUCCESS), cardToken);
        assertThat(cb.getStatus()).as(cb.getContentAsString()).isEqualTo(200);
        // card on file: provisioning is queued or running; the card token is still within its replay window
        MockHttpServletResponse late = abandon(c.email(), "cardSetupToken", cardToken);
        assertCode(late, 409, "SIGNUP_PROVISIONING_STARTED");
        assertThat(body(late).get("description").asText()).isEqualTo("This shop is already being set up and can no longer be cancelled.");
        awaitActive(c.slug());
        assertThat(tenants(c.email())).isEqualTo(1);
        // resume is refused too (the generic 400), and the e-mail is now a finished shop
        assertGeneric400(resume(signupBody(c), "123456"), BAD_CODE);
        assertCode(signupRaw(signupBody(c).put("slug", c.slug() + "-2")), 409, "SIGNUP_EMAIL_REGISTERED");

        // a FAILED provisioning with a fresh code (the /resend path): a valid code, but provisioning has started -> 409, kept
        Signup f = newSignup();
        fresh(f);
        exec("UPDATE master.tenants SET status = 'FAILED' WHERE slug = ?", f.slug());
        assertCode(abandon(f.email(), "otp", knownOtp(f.slug())), 409, "SIGNUP_PROVISIONING_STARTED");
        assertThat(tenants(f.email())).isEqualTo(1);
        assertCode(signupRaw(signupBody(f)), 409, "SIGNUP_EMAIL_REGISTERED");
    }

    // ------------------------------------------------------------------------------------------ AC5 finished shop / in flight

    @Test
    void anEmailWhoseProvisioningIsQueued_isRefusedWithTheStableCode_noCodeSent_andResumeIsRefused() throws Exception {
        Signup s = newSignup();
        fresh(s);
        // verified without a card step = provisioning queued (simulated without queueing it, so the state stays put)
        exec("UPDATE master.tenant_signups SET verified_at = now() WHERE tenant_id = ?", tenantIdOf(s.slug()));
        String code = otpHash(s.email());
        MockHttpServletResponse r = signupRaw(signupBody(s).put("slug", s.slug() + "-z"));
        assertCode(r, 409, "SIGNUP_EMAIL_REGISTERED");
        assertThat(body(r).get("description").asText()).isEqualTo("This email already has a shop. Log in or reset your password.");
        assertThat(r.getContentAsString()).doesNotContain(s.slug());
        assertThat(otpHash(s.email())).isEqualTo(code);
        assertGeneric400(resume(signupBody(s), "123456"), BAD_CODE);
        assertThat(tenants(s.email())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.tenants WHERE slug = ?", s.slug() + "-z")).isZero();
        // AC3: still PENDING (the worker has not claimed it) but provisioning is queued: a valid code cannot abandon it
        assertCode(abandon(s.email(), "otp", knownOtp(s.slug())), 409, "SIGNUP_PROVISIONING_STARTED");
        assertThat(tenants(s.email())).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ AC4 TTL

    @Test
    void neverVerifiedSignup_holdsSlugAndEmailForSixtyMinutes_aVerifiedOneInTheCardStepFor24Hours() throws Exception {
        Signup s = newSignup();
        fresh(s);
        Signup rival = new Signup(s.slug(), "rival." + s.email());
        exec("UPDATE master.tenants SET created_at = now() - interval '59 minutes' WHERE slug = ?", s.slug());
        assertCode(signupRaw(signupBody(rival)), 409, "SIGNUP_SLUG_TAKEN");
        exec("UPDATE master.tenants SET created_at = now() - interval '61 minutes' WHERE slug = ?", s.slug());
        assertThat(signupRaw(signupBody(rival)).getStatus()).as("the squat expired after 60 min").isEqualTo(201);
        assertThat(tenants(s.email())).isZero();

        // the same e-mail after 60 min gets a fresh signup, not a resume
        Signup old = newSignup();
        fresh(old);
        exec("UPDATE master.tenants SET created_at = now() - interval '61 minutes' WHERE slug = ?", old.slug());
        assertThat(signupRaw(signupBody(old)).getStatus()).isEqualTo(201);
        assertThat(tenants(old.email())).isEqualTo(1);

        // verified, waiting for its card: still held after 2 h (also after a /resend cleared verified_at), freed after 24 h
        enableBilling();
        Signup v = newSignup();
        signupAndVerify(v);
        Signup rival2 = new Signup(v.slug(), "rival." + v.email());
        exec("UPDATE master.tenants SET created_at = now() - interval '2 hours' WHERE slug = ?", v.slug());
        assertCode(signupRaw(signupBody(rival2)), 409, "SIGNUP_SLUG_TAKEN");
        exec("UPDATE master.tenant_signups SET verified_at = NULL WHERE tenant_id = ?", tenantIdOf(v.slug()));
        assertCode(signupRaw(signupBody(rival2)), 409, "SIGNUP_SLUG_TAKEN");
        exec("UPDATE master.tenants SET created_at = now() - interval '25 hours' WHERE slug = ?", v.slug());
        assertThat(signupRaw(signupBody(rival2)).getStatus()).isEqualTo(201);
        assertThat(tenants(v.email())).isZero();
    }

    // ------------------------------------------------------------------------------------------ races

    @Test
    void twoConcurrentResumesWithTheCorrectCode_exactlyOneWins_oneTenantRow() throws Exception {
        Signup s = newSignup();
        fresh(s);
        String otp = knownOtp(s.slug());
        List<Integer> statuses = race(List.of(
                () -> resume(changedDetails(s, s.slug() + "-r1"), otp).getStatus(),
                () -> resume(changedDetails(s, s.slug() + "-r2"), otp).getStatus()));
        assertThat(statuses).containsExactlyInAnyOrder(202, 400);
        assertThat(tenants(s.email())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.tenants WHERE slug IN (?, ?)", s.slug() + "-r1", s.slug() + "-r2")).isEqualTo(1);
    }

    @Test
    void resumeAndAbandonAtTheSameTime_oneWins_andTheStateMatchesTheWinner() throws Exception {
        for (int round = 0; round < 3; round++) {
            Signup s = newSignup();
            String token = fresh(s);
            String otp = knownOtp(s.slug());
            List<Integer> st = race(List.of(
                    () -> resume(signupBody(s), otp).getStatus(),
                    () -> abandon(s.email(), "signupToken", token).getStatus()));
            if (st.get(0) == 202) {
                assertThat(st.get(1)).as("the verify killed the signup token").isEqualTo(400);
                assertThat(tenants(s.email())).isEqualTo(1);
            } else {
                assertThat(st).containsExactly(400, 200);
                assertThat(tenants(s.email())).isZero();
            }
        }
    }

    private interface Call {
        int run() throws Exception;
    }

    private static List<Integer> race(List<Call> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (Call c : calls) {
                fs.add(pool.submit(() -> {
                    gate.await();
                    return c.run();
                }));
            }
            gate.countDown();
            List<Integer> out = new ArrayList<>();
            for (Future<Integer> f : fs) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------------ secrets never logged

    @Test
    void noPasswordHashCodeOrTokenReachesALogLine() throws Exception {
        Signup s = newSignup();
        try (LogCapture logs = new LogCapture()) {
            MockHttpServletResponse created = signupRaw(signupBody(s));
            String token = body(created).at("/data/signupToken").asText();
            signupRaw(changedDetails(s, s.slug()));
            String otp = knownOtp(s.slug());
            resume(changedDetails(s, s.slug()), "000000");
            String hash = string("SELECT password_hash FROM master.tenant_signups WHERE tenant_id = ?", tenantIdOf(s.slug()));
            Signup t = newSignup();
            String tToken = body(signupRaw(signupBody(t))).at("/data/signupToken").asText();
            abandon(t.email(), "signupToken", tToken);
            assertThat(resume(changedDetails(s, s.slug()), otp).getStatus()).isEqualTo(202);
            String text = logs.text();
            assertThat(text).doesNotContain(PASSWORD).doesNotContain(NEW_PASSWORD).doesNotContain(hash).doesNotContain(token)
                    .doesNotContain(tToken).doesNotContain("otp=" + otp)
                    .as("no BCrypt hash at all (the new one is only known to the server)").doesNotContainPattern("\\$2[aby]\\$\\d\\d\\$");
        }
        awaitActive(s.slug());
    }
}
