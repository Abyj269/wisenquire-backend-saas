package com.leads.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.RequestTraceFilter;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Module 21 (Step 6.7): audit rows for platform-console actions. They go to {@code audit_log} like tenant actions:
 * {@code organization_id} = the tenant concerned (NULL for platform-wide changes), {@code actor_user_id} = NULL (not a
 * tenant user) and {@code impersonated_by} = the platform user who acted. Written in the caller's transaction.
 */
@Component
@RequiredArgsConstructor
public class PlatformAudit {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public void record(Long organizationId, long platformUserId, String action, String entityType, Object entityId, Map<String, ?> details) {
        String after;
        try {
            after = details == null ? null : json.writeValueAsString(details);
        } catch (Exception e) {
            after = null;
        }
        jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, impersonated_by, action, entity_type, entity_id, after_json, outcome, http_status, trace_id)"
                        + " VALUES (?, NULL, ?, ?, ?, ?, ?, 'SUCCESS', 200, ?)",
                organizationId, platformUserId, action.length() > 200 ? action.substring(0, 200) : action, entityType,
                entityId == null ? null : String.valueOf(entityId), after, MDC.get(RequestTraceFilter.MDC_TRACE_ID));
    }
}
