package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.platform.Totp;
import com.leads.util.AdCredentialEncryptor;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Step 6.6: platform users with a known password and TOTP secret, and the two-step platform login, for ITs. */
final class PlatformTestSupport {

    static final String PASSWORD = "Platform-Test-Pass-1";
    private static final AtomicInteger SEQ = new AtomicInteger();

    record PlatformUser(long id, String email, String secret) { }

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final MockMvc mvc;
    private final ObjectMapper json;
    private final Clock clock;

    PlatformTestSupport(JdbcTemplate jdbc, PasswordEncoder encoder, MockMvc mvc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.mvc = mvc;
        this.json = json;
        this.clock = clock;
    }

    /** A platform user; {@code withMfa} = MFA already set up with a known secret. */
    PlatformUser user(String roles, boolean withMfa) {
        String email = "platform" + SEQ.incrementAndGet() + "-" + System.nanoTime() + "@platform.it.test";
        String secret = withMfa ? Totp.newSecret() : null;
        String stored = secret == null ? null : "totp:v1:" + new AdCredentialEncryptor().convertToDatabaseColumn(secret);
        jdbc.update("INSERT INTO platform_users (email, password_hash, full_name, mfa_secret, roles) VALUES (?, ?, 'IT Platform', ?, ?)",
                email, encoder.encode(PASSWORD), stored, roles);
        long id = jdbc.queryForObject("SELECT id FROM platform_users WHERE email = ?", Long.class, email);
        return new PlatformUser(id, email, secret);
    }

    /** A client address per call, so the per-IP login limit never trips across test classes. */
    static MockHttpServletRequestBuilder fromRandomIp(MockHttpServletRequestBuilder b) {
        String ip = "198.51.100." + ThreadLocalRandom.current().nextInt(1, 255);
        return b.with(r -> { r.setRemoteAddr(ip); return r; });
    }

    MvcResult call(MockHttpServletRequestBuilder b, String body) throws Exception {
        return mvc.perform(fromRandomIp(b).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    JsonNode loginStep1(String email, String password) throws Exception {
        MvcResult r = call(post("/platform/auth/login"), json.writeValueAsString(java.util.Map.of("email", email, "password", password)));
        if (r.getResponse().getStatus() != 200) throw new AssertionError("login " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString());
    }

    MvcResult mfa(String challengeId, String code, String recoveryCode) throws Exception {
        var body = new java.util.HashMap<String, String>();
        body.put("challengeId", challengeId);
        if (code != null) body.put("code", code);
        if (recoveryCode != null) body.put("recoveryCode", recoveryCode);
        return call(post("/platform/auth/mfa"), json.writeValueAsString(body));
    }

    String codeAt(String secret, int stepOffset) {
        return Totp.code(secret, Totp.step(clock.instant().getEpochSecond()) + stepOffset);
    }

    /** Full login of a user with MFA set up; returns the platform token. Uses the next time step (never reused). */
    String token(PlatformUser u) throws Exception {
        JsonNode c = loginStep1(u.email(), PASSWORD);
        Long last = jdbc.queryForObject("SELECT mfa_last_step FROM platform_users WHERE id = ?", Long.class, u.id());
        long now = Totp.step(clock.instant().getEpochSecond());
        int offset = last == null || last < now - 1 ? 0 : (int) (last - now + 1);
        if (offset > 1) throw new AssertionError("no unused TOTP step left in the window");
        MvcResult r = mfa(c.get("challengeId").asText(), codeAt(u.secret(), offset), null);
        if (r.getResponse().getStatus() != 200) throw new AssertionError("mfa " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString()).get("accessToken").asText();
    }
}
