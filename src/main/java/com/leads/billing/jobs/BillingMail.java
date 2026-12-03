package com.leads.billing.jobs;

import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Who receives billing emails for an organization: the billing profile's email when set, otherwise the owner, otherwise
 * up to 5 organization admins. Queued in the outbox (sent later, never inside the caller's HTTP work).
 */
@Component
@RequiredArgsConstructor
public class BillingMail {

    private final JdbcTemplate jdbc;
    private final EmailOutbox outbox;

    public int send(long org, MailTemplate template, Map<String, ?> vars) {
        List<String> to = jdbc.queryForList("SELECT email FROM billing_profiles WHERE organization_id = ? AND email IS NOT NULL AND email <> ''", String.class, org);
        if (to.isEmpty()) to = jdbc.queryForList("SELECT u.email FROM organizations o JOIN users u ON u.id = o.owner_user_id WHERE o.id = ? AND u.is_active = 1",
                String.class, org);
        if (to.isEmpty()) to = jdbc.queryForList("SELECT u.email FROM users u JOIN roles r ON r.id = u.role_id WHERE u.organization_id = ? "
                + "AND u.is_active = 1 AND r.role_level = 'ORGANIZATION' ORDER BY u.id LIMIT 5", String.class, org);
        for (String address : to) outbox.enqueue(address, template, vars);
        return to.size();
    }

    public String organizationName(long org) {
        List<String> n = jdbc.queryForList("SELECT name FROM organizations WHERE id = ?", String.class, org);
        return n.isEmpty() ? "your organization" : n.get(0);
    }
}
