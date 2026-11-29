package com.leads.tenant.data;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Module 03 P2 (Step 6.4): which rows of which tables belong to one organization, worked out from the live schema
 * (information_schema), so a table added by a later module is covered without a code change. Used by the purge
 * (delete order) and by the tenant export (what to export).
 *
 * <p>Every table gets the cheapest chain of foreign keys up to {@code organizations} ("ownership path"). A NOT NULL
 * foreign key costs 1, a nullable one 100 (a nullable hop would miss rows where it is NULL, e.g. an inbound message
 * without a sender), and a soft link 10: a column named {@code organization_id}, {@code company_id} or
 * {@code branch_id} with no foreign key (e.g. {@code ai_call_usage}). Tables with no path hold no tenant data
 * (platform tables such as {@code feature_flags}, {@code shedlock}, {@code email_outbox}).
 *
 * <p>A path only ever joins upwards to the organization, so a row is selected only when it is linked to that
 * organization: another organization's rows can never match.
 */
@Component
public class TenantDataMap {

    public static final String ROOT = "organizations";
    private static final Map<String, String> SOFT_LINKS = Map.of("organization_id", "organizations", "company_id", "companies", "branch_id", "branches");

    /** One foreign key (or soft link): {@code table.column -> refTable.refColumn}. */
    public record Link(String table, String column, String refTable, String refColumn, boolean nullable, boolean soft) {
        int cost() { return soft ? 10 : nullable ? 100 : 1; }
    }

    /** A table's way up to the organization: hops from the table itself to {@code organizations}. */
    public record TablePath(String table, List<Link> hops, int cost, List<String> primaryKey) {
        /** {@code FROM ... WHERE ...} selecting this table's rows of one organization (alias t0; one {@code ?}). */
        public String fromWhere() {
            if (hops.isEmpty()) return q(table) + " t0 WHERE t0." + q("id") + " = ?";
            StringBuilder sb = new StringBuilder(q(table)).append(" t0");
            for (int i = 0; i < hops.size() - 1; i++) {
                Link h = hops.get(i);
                sb.append(" JOIN ").append(q(h.refTable())).append(" t").append(i + 1)
                        .append(" ON t").append(i).append('.').append(q(h.column())).append(" = t").append(i + 1).append('.').append(q(h.refColumn()));
            }
            Link last = hops.get(hops.size() - 1);
            return sb.append(" WHERE t").append(hops.size() - 1).append('.').append(q(last.column())).append(" = ?").toString();
        }

        public boolean hasNullableHop() { return hops.stream().anyMatch(h -> h.nullable() || h.soft()); }
    }

    /** The whole picture for one schema state. */
    public record Plan(Map<String, TablePath> paths, List<String> deleteOrder, List<Link> nullBeforeDelete,
                       Map<String, List<String>> columns) { }

    private final JdbcTemplate jdbc;

    public TenantDataMap(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Plan plan() {
        List<String> tables = jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() "
                + "AND table_type = 'BASE TABLE'", String.class).stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        Map<String, List<String>> columns = new LinkedHashMap<>();
        Map<String, Boolean> nullable = new HashMap<>();
        jdbc.query("SELECT table_name, column_name, is_nullable FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "ORDER BY table_name, ordinal_position", rs -> {
            String t = rs.getString(1).toLowerCase(Locale.ROOT), c = rs.getString(2).toLowerCase(Locale.ROOT);
            columns.computeIfAbsent(t, k -> new ArrayList<>()).add(c);
            nullable.put(t + "." + c, "YES".equals(rs.getString(3)));
        });
        Map<String, List<String>> primaryKeys = new HashMap<>();
        jdbc.query("SELECT table_name, column_name FROM information_schema.key_column_usage WHERE table_schema = DATABASE() "
                + "AND constraint_name = 'PRIMARY' ORDER BY table_name, ordinal_position",
                rs -> { primaryKeys.computeIfAbsent(rs.getString(1).toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(rs.getString(2).toLowerCase(Locale.ROOT)); });
        List<Link> links = new ArrayList<>();
        Set<String> linked = new HashSet<>();
        jdbc.query("SELECT table_name, column_name, referenced_table_name, referenced_column_name FROM information_schema.key_column_usage "
                + "WHERE table_schema = DATABASE() AND referenced_table_name IS NOT NULL", rs -> {
            String t = rs.getString(1).toLowerCase(Locale.ROOT), c = rs.getString(2).toLowerCase(Locale.ROOT);
            links.add(new Link(t, c, rs.getString(3).toLowerCase(Locale.ROOT), rs.getString(4).toLowerCase(Locale.ROOT),
                    nullable.getOrDefault(t + "." + c, true), false));
            linked.add(t + "." + c);
        });
        for (String t : tables) {
            for (Map.Entry<String, String> soft : SOFT_LINKS.entrySet()) {
                String c = soft.getKey();
                if (t.equals(soft.getValue()) || !columns.getOrDefault(t, List.of()).contains(c) || linked.contains(t + "." + c)) continue;
                if (tables.contains(soft.getValue())) links.add(new Link(t, c, soft.getValue(), "id", true, true));
            }
        }
        return build(tables, columns, primaryKeys, links);
    }

    static Plan build(List<String> tables, Map<String, List<String>> columns, Map<String, List<String>> primaryKeys, List<Link> links) {
        // Cheapest ownership path for every table (Dijkstra from the root over "child -> parent" links, reversed).
        Map<String, List<Link>> byParent = links.stream().collect(Collectors.groupingBy(Link::refTable));
        Map<String, TablePath> paths = new LinkedHashMap<>();
        Map<String, Integer> best = new HashMap<>();
        PriorityQueue<TablePath> queue = new PriorityQueue<>(Comparator.comparingInt(TablePath::cost).thenComparing(TablePath::table));
        queue.add(new TablePath(ROOT, List.of(), 0, primaryKeys.getOrDefault(ROOT, List.of("id"))));
        best.put(ROOT, 0);
        while (!queue.isEmpty()) {
            TablePath p = queue.poll();
            if (paths.containsKey(p.table())) continue;
            paths.put(p.table(), p);
            for (Link l : byParent.getOrDefault(p.table(), List.of())) {
                if (l.table().equals(ROOT) || paths.containsKey(l.table()) || l.table().equals(l.refTable())) continue;
                int cost = p.cost() + l.cost();
                if (cost < best.getOrDefault(l.table(), Integer.MAX_VALUE)) {
                    best.put(l.table(), cost);
                    List<Link> hops = new ArrayList<>();
                    hops.add(l);
                    hops.addAll(p.hops());
                    queue.add(new TablePath(l.table(), List.copyOf(hops), cost, primaryKeys.getOrDefault(l.table(), List.of())));
                }
            }
        }

        // Delete order: a table only after every tenant table that references it (real foreign keys only).
        Set<String> tenant = paths.keySet();
        Set<Link> pathLinks = paths.values().stream().flatMap(p -> p.hops().stream()).collect(Collectors.toSet());
        List<Link> constraints = links.stream().filter(l -> !l.soft() && tenant.contains(l.table()) && tenant.contains(l.refTable())).toList();
        List<Link> nullFirst = new ArrayList<>();
        Map<String, Set<Link>> incoming = new HashMap<>(); // parent -> links from children still to delete
        for (String t : tenant) incoming.put(t, new HashSet<>());
        for (Link l : constraints) {
            if (l.table().equals(l.refTable())) {
                if (!l.nullable()) throw new IllegalStateException("Cannot purge " + l.table() + ": NOT NULL self reference " + l.column());
                nullFirst.add(l);
            } else {
                incoming.get(l.refTable()).add(l);
            }
        }
        List<String> order = new ArrayList<>();
        Set<String> remaining = new TreeSet<>(tenant);
        while (!remaining.isEmpty()) {
            Optional<String> next = remaining.stream().filter(t -> incoming.get(t).isEmpty()).findFirst();
            if (next.isPresent()) {
                String t = next.get();
                order.add(t);
                remaining.remove(t);
                for (Set<Link> in : incoming.values()) in.removeIf(l -> l.table().equals(t));
                continue;
            }
            // A cycle (e.g. organizations.owner_user_id <-> users.organization_id): break it at a nullable link that
            // no ownership path uses, by setting it to NULL for the organization's rows before deleting.
            Link breakAt = remaining.stream().flatMap(t -> incoming.get(t).stream())
                    .filter(l -> l.nullable() && !pathLinks.contains(l)).min(Comparator.comparing(Link::table).thenComparing(Link::column))
                    .orElseThrow(() -> new IllegalStateException("Cannot order the purge: cycle without a nullable link among " + remaining));
            nullFirst.add(breakAt);
            incoming.get(breakAt.refTable()).remove(breakAt);
        }
        return new Plan(paths, List.copyOf(order), List.copyOf(nullFirst), columns);
    }

    static String q(String identifier) {
        if (!identifier.matches("[a-z0-9_]+")) throw new IllegalArgumentException("Unexpected identifier " + identifier);
        return "`" + identifier + "`";
    }
}
