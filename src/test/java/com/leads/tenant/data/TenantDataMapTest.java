package com.leads.tenant.data;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Step 6.4: ownership paths and delete order on a small schema shaped like the real one. */
class TenantDataMapTest {

    private static TenantDataMap.Link fk(String t, String c, String ref, boolean nullable) {
        return new TenantDataMap.Link(t, c, ref, "id", nullable, false);
    }

    private static TenantDataMap.Plan plan() {
        List<String> tables = List.of("organizations", "users", "companies", "conversations", "messages", "ai_usage", "feature_flags", "user_companies", "tags");
        Map<String, List<String>> pks = Map.of("organizations", List.of("id"), "users", List.of("id"), "companies", List.of("id"),
                "conversations", List.of("id"), "messages", List.of("id"), "ai_usage", List.of("id"), "feature_flags", List.of("flag_key"),
                "user_companies", List.of("user_id", "company_id"), "tags", List.of("id"));
        List<TenantDataMap.Link> links = List.of(
                fk("organizations", "owner_user_id", "users", true),       // cycle with users.organization_id
                fk("users", "organization_id", "organizations", true),
                fk("companies", "organization_id", "organizations", false),
                fk("conversations", "company_id", "companies", false),
                fk("conversations", "assigned_agent_id", "users", true),
                fk("messages", "conversation_id", "conversations", false),
                fk("messages", "sent_by_user_id", "users", true),          // nullable: inbound messages have no sender
                fk("user_companies", "user_id", "users", false),
                fk("user_companies", "company_id", "companies", false),
                fk("tags", "parent_id", "tags", true),                      // nullable self reference
                fk("tags", "company_id", "companies", false),
                new TenantDataMap.Link("ai_usage", "company_id", "companies", "id", true, true)); // soft link (no FK)
        return TenantDataMap.build(tables, Map.of(), pks, links);
    }

    @Test
    void pathsPreferRequiredForeignKeys() {
        TenantDataMap.Plan p = plan();
        assertEquals(List.of("conversation_id", "company_id", "organization_id"),
                p.paths().get("messages").hops().stream().map(TenantDataMap.Link::column).toList(),
                "an inbound message (no sender) is still found through its conversation");
        assertEquals("companies", p.paths().get("ai_usage").hops().get(0).refTable(), "a soft link counts");
        assertFalse(p.paths().containsKey("feature_flags"), "platform tables hold no tenant data");
        assertTrue(p.paths().get("organizations").hops().isEmpty());
        assertEquals("`messages` t0 JOIN `conversations` t1 ON t0.`conversation_id` = t1.`id` JOIN `companies` t2 ON t1.`company_id` = t2.`id` "
                + "WHERE t2.`organization_id` = ?", p.paths().get("messages").fromWhere());
    }

    @Test
    void childrenAreDeletedBeforeTheirParentsAndCyclesAreBrokenAtANullableLink() {
        TenantDataMap.Plan p = plan();
        List<String> order = p.deleteOrder();
        assertEquals("organizations", order.get(order.size() - 1));
        assertTrue(order.indexOf("messages") < order.indexOf("conversations"));
        assertTrue(order.indexOf("messages") < order.indexOf("users"));
        assertTrue(order.indexOf("conversations") < order.indexOf("companies"));
        assertTrue(order.indexOf("user_companies") < order.indexOf("users"));
        assertTrue(order.indexOf("users") < order.indexOf("organizations"));
        assertTrue(p.nullBeforeDelete().stream().anyMatch(l -> l.table().equals("organizations") && l.column().equals("owner_user_id")));
        assertTrue(p.nullBeforeDelete().stream().anyMatch(l -> l.table().equals("tags") && l.column().equals("parent_id")));
    }

    @Test
    void identifiersAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> TenantDataMap.q("users; DROP TABLE x"));
    }
}
