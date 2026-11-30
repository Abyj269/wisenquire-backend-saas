package com.leads.signup;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.model.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Module 20 P2 (Step 6.9a) item 2: versioned Terms / Privacy / DPA (V85). The current version of a type is the newest
 * published one. A version published with {@code requires_reacceptance} is "pending" for every user who has not
 * accepted it (TERMS and PRIVACY: every user; DPA: the organization owner); the frontend blocks the app until it is
 * accepted. Sign-up must accept the current TERMS and PRIVACY.
 */
@Service
@RequiredArgsConstructor
public class LegalService {

    public static final Set<String> TYPES = Set.of("TERMS", "PRIVACY", "DPA");

    private final JdbcTemplate jdbc;

    public record LegalDocument(long id, String type, String version, String url, String content, String contentHash,
                                LocalDateTime publishedAt, boolean requiresReacceptance) { }

    /** What the profile carries for each document still to accept. */
    public record PendingAcceptance(long documentId, String type, String version, String url) { }

    public record Accepted(String type, String version) { }

    private static String type(String raw) {
        String t = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(t)) throw new ApiException(ErrorCode.NOT_FOUND, "Unknown document.");
        return t;
    }

    private static final String SELECT = "SELECT id, type, version, url, content_markdown, content_hash, published_at, requires_reacceptance "
            + "FROM legal_documents";

    private static LegalDocument map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LegalDocument(rs.getLong("id"), rs.getString("type"), rs.getString("version"), rs.getString("url"),
                rs.getString("content_markdown"), rs.getString("content_hash"), rs.getTimestamp("published_at").toLocalDateTime(),
                rs.getBoolean("requires_reacceptance"));
    }

    public java.util.Optional<LegalDocument> currentOf(String type) {
        List<LegalDocument> docs = jdbc.query(SELECT + " WHERE type = ? AND published_at <= NOW(6) ORDER BY published_at DESC, id DESC LIMIT 1",
                (rs, i) -> map(rs), type);
        return docs.stream().findFirst();
    }

    @Transactional(readOnly = true)
    public LegalDocument current(String rawType) {
        return currentOf(type(rawType)).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No published version yet."));
    }

    /**
     * Sign-up: the accepted list must name the current TERMS and PRIVACY versions (and may name the current DPA).
     * Returns the document ids to record.
     */
    public List<Long> requireSignupAcceptance(List<Accepted> accepted) {
        List<Long> ids = new ArrayList<>();
        for (String t : List.of("TERMS", "PRIVACY", "DPA")) {
            LegalDocument current = currentOf(t).orElse(null);
            boolean given = accepted != null && current != null && accepted.stream()
                    .anyMatch(a -> a != null && t.equalsIgnoreCase(a.type()) && current.version().equals(a.version()));
            if (given) ids.add(current.id());
            else if (!t.equals("DPA")) throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Please accept the current Terms of Service and Privacy Policy.", Map.of("fields", List.of(Map.of("field", "acceptedDocs",
                    "message", "The current " + t + " version must be accepted."))));
        }
        return ids;
    }

    public void record(long userId, Long organizationId, List<Long> documentIds, String ip, String userAgent) {
        for (Long doc : documentIds) {
            jdbc.update("INSERT IGNORE INTO legal_acceptances (user_id, organization_id, document_id, ip, user_agent) VALUES (?,?,?,?,?)",
                    userId, organizationId, doc, cut(ip, 64), cut(userAgent, 255));
        }
    }

    /** Versions this user must accept before using the app. */
    public List<PendingAcceptance> pendingFor(User user) {
        if (user == null || user.getId() == null || user.getOrganization() == null) return List.of();
        // owner_user_id is NULL for orgs created before module 20 (a list element can be null; findFirst() cannot hold it).
        List<Long> owners = jdbc.queryForList("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, user.getOrganization().getId());
        Long owner = owners.isEmpty() ? null : owners.get(0);
        List<PendingAcceptance> out = new ArrayList<>();
        for (String t : List.of("TERMS", "PRIVACY", "DPA")) {
            if (t.equals("DPA") && !user.getId().equals(owner)) continue;
            LegalDocument current = currentOf(t).orElse(null);
            if (current == null || !current.requiresReacceptance()) continue;
            Integer done = jdbc.queryForObject("SELECT COUNT(*) FROM legal_acceptances WHERE user_id = ? AND document_id = ?", Integer.class,
                    user.getId(), current.id());
            if (done == null || done == 0) out.add(new PendingAcceptance(current.id(), t, current.version(), current.url()));
        }
        return out;
    }

    /** POST /me/legal-acceptances: only current versions can be accepted (an old link cannot record an old version). */
    @Transactional
    public List<PendingAcceptance> accept(User user, List<Long> documentIds, String ip, String userAgent) {
        if (documentIds == null || documentIds.isEmpty()) throw new ApiException(ErrorCode.VALIDATION_FAILED, "documentIds is required.");
        List<Long> currentIds = new ArrayList<>();
        for (String t : TYPES) currentOf(t).ifPresent(d -> currentIds.add(d.id()));
        for (Long id : documentIds) {
            if (!currentIds.contains(id)) throw new ApiException(ErrorCode.VALIDATION_FAILED, "Only the current version of a document can be accepted.");
        }
        record(user.getId(), user.getOrganization() == null ? null : user.getOrganization().getId(), documentIds, ip, userAgent);
        return pendingFor(user);
    }

    private static String cut(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max); }
}
