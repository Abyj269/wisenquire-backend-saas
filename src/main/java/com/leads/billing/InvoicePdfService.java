package com.leads.billing;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 section 3.5 (Step 7.2): the invoice and credit-note PDF in two layouts, the GST Tax Invoice (India:
 * GSTINs, place of supply with state name and code, SAC per line, CGST/SGST or IGST per line and in the totals, reverse
 * charge, LUT note, amount in words) and the UAE Tax Invoice (TRNs, VAT 5%, AED). One template
 * ({@code templates/billing-document.html}); the quotation PDF is untouched. A document of a PLACEHOLDER issuing entity
 * carries a watermark: it is not a valid tax invoice. The wording is DRAFT until the CA / accountant signs it off (Q7).
 */
@Service
@RequiredArgsConstructor
public class InvoicePdfService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    /** India's GST state codes (place of supply is printed as "29 - Karnataka"). */
    static final Map<String, String> STATES = Map.ofEntries(
            Map.entry("01", "Jammu and Kashmir"), Map.entry("02", "Himachal Pradesh"), Map.entry("03", "Punjab"), Map.entry("04", "Chandigarh"),
            Map.entry("05", "Uttarakhand"), Map.entry("06", "Haryana"), Map.entry("07", "Delhi"), Map.entry("08", "Rajasthan"),
            Map.entry("09", "Uttar Pradesh"), Map.entry("10", "Bihar"), Map.entry("11", "Sikkim"), Map.entry("12", "Arunachal Pradesh"),
            Map.entry("13", "Nagaland"), Map.entry("14", "Manipur"), Map.entry("15", "Mizoram"), Map.entry("16", "Tripura"),
            Map.entry("17", "Meghalaya"), Map.entry("18", "Assam"), Map.entry("19", "West Bengal"), Map.entry("20", "Jharkhand"),
            Map.entry("21", "Odisha"), Map.entry("22", "Chhattisgarh"), Map.entry("23", "Madhya Pradesh"), Map.entry("24", "Gujarat"),
            Map.entry("26", "Dadra and Nagar Haveli and Daman and Diu"), Map.entry("27", "Maharashtra"), Map.entry("29", "Karnataka"),
            Map.entry("30", "Goa"), Map.entry("31", "Lakshadweep"), Map.entry("32", "Kerala"), Map.entry("33", "Tamil Nadu"),
            Map.entry("34", "Puducherry"), Map.entry("35", "Andaman and Nicobar Islands"), Map.entry("36", "Telangana"),
            Map.entry("37", "Andhra Pradesh"), Map.entry("38", "Ladakh"), Map.entry("97", "Other Territory"));

    private final JdbcTemplate jdbc;
    private final BillingService billing;
    private final TemplateEngine templates;

    public byte[] invoicePdf(long invoiceId) {
        Map<String, Object> inv = billing.invoice(invoiceId);
        if ("DRAFT".equals(inv.get("status"))) throw BillingService.validation("A draft has no PDF yet: issue it first.");
        @SuppressWarnings("unchecked") List<Map<String, Object>> lines = (List<Map<String, Object>>) inv.get("lines");
        return render(inv, lines, false, null);
    }

    public byte[] creditNotePdf(long creditNoteId) {
        Map<String, Object> cn = billing.creditNoteDetail(creditNoteId);
        Map<String, Object> inv = billing.invoice(((Number) cn.get("original_invoice_id")).longValue());
        Map<String, Object> doc = new LinkedHashMap<>(inv);
        for (String k : new String[]{"number", "issue_date", "net_total", "tax_total", "gross_total", "currency"}) doc.put(k, cn.get(k));
        doc.put("due_date", null);
        @SuppressWarnings("unchecked") List<Map<String, Object>> lines = (List<Map<String, Object>>) cn.get("lines");
        return render(doc, lines, true, cn);
    }

    private byte[] render(Map<String, Object> doc, List<Map<String, Object>> lines, boolean credit, Map<String, Object> cn) {
        Map<String, Object> entity = jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", doc.get("issuing_entity_id"));
        boolean india = "IN".equals(entity.get("country"));
        String currency = (String) doc.get("currency");

        Context ctx = new Context(Locale.ENGLISH);
        ctx.setVariable("india", india);
        ctx.setVariable("credit", credit);
        ctx.setVariable("title", credit ? (india ? "Credit Note" : "Tax Credit Note") : "Tax Invoice");
        ctx.setVariable("watermark", truthy(entity.get("placeholder")) ? "DRAFT - placeholder issuer, not a valid tax invoice" : null);
        ctx.setVariable("supplierName", entity.get("legal_name"));
        ctx.setVariable("supplierAddress", join(entity.get("address_lines"), entity.get("city"), entity.get("postal_code")));
        ctx.setVariable("supplierTaxLabel", india ? "GSTIN" : "TRN");
        ctx.setVariable("supplierTaxId", doc.get("supplier_tax_id") != null ? doc.get("supplier_tax_id") : entity.get("tax_id"));
        ctx.setVariable("supplierState", india ? state((String) entity.get("state_code")) : null);
        ctx.setVariable("customerName", doc.get("customer_name"));
        ctx.setVariable("customerAddress", doc.get("customer_address"));
        ctx.setVariable("customerTaxLabel", india ? "GSTIN" : "TRN");
        ctx.setVariable("customerTaxId", doc.get("recipient_tax_id"));
        ctx.setVariable("placeOfSupply", india && doc.get("place_of_supply_state") != null ? state((String) doc.get("place_of_supply_state"))
                : india && "EXPORT".equals(doc.get("supply_type")) ? "96 - Other Country (export)" : null);
        ctx.setVariable("number", doc.get("number"));
        ctx.setVariable("issueDate", date(doc.get("issue_date")));
        ctx.setVariable("dueDate", date(doc.get("due_date")));
        ctx.setVariable("originalNumber", credit ? cn.get("invoice_number") : null);
        ctx.setVariable("reason", credit ? cn.get("reason") : null);
        ctx.setVariable("reverseCharge", truthy(doc.get("reverse_charge")) ? "Yes" : "No");
        ctx.setVariable("note", doc.get("invoice_note"));
        // 2026-12-07 (manual checkout): where to pay, on an invoice not yet paid.
        ctx.setVariable("payTo", !credit && "ISSUED".equals(doc.get("status")) ? payTo(entity) : List.of());
        ctx.setVariable("currency", currency);

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, BigDecimal> componentTotals = new LinkedHashMap<>();
        int no = 1;
        for (Map<String, Object> l : lines) {
            List<TaxEngine.ComponentAmount> comps = billing.readComponents((String) l.get("tax_components"));
            List<String> compText = new ArrayList<>();
            for (TaxEngine.ComponentAmount c : comps) {
                compText.add(c.name() + " " + c.rate().stripTrailingZeros().toPlainString() + "%: " + BillingRules.format(c.amount(), currency));
                componentTotals.merge(c.name() + " " + c.rate().stripTrailingZeros().toPlainString() + "%", c.amount(), BigDecimal::add);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("no", no++);
            row.put("description", l.get("description"));
            row.put("sac", l.get("sac_code"));
            row.put("quantity", l.get("quantity") == null ? "" : ((BigDecimal) l.get("quantity")).stripTrailingZeros().toPlainString());
            row.put("unitPrice", l.get("unit_price") == null ? "" : BillingRules.format((BigDecimal) l.get("unit_price"), currency));
            row.put("net", BillingRules.format((BigDecimal) l.get("net"), currency));
            row.put("taxes", compText.isEmpty() ? List.of(india ? "Zero-rated" : "VAT 0%") : compText);
            row.put("gross", BillingRules.format((BigDecimal) l.get("gross"), currency));
            rows.add(row);
        }
        ctx.setVariable("lines", rows);
        List<Map<String, String>> totals = new ArrayList<>();
        componentTotals.forEach((k, v) -> totals.add(Map.of("label", k, "amount", BillingRules.format(v, currency))));
        ctx.setVariable("componentTotals", totals);
        ctx.setVariable("netTotal", BillingRules.format((BigDecimal) doc.get("net_total"), currency));
        ctx.setVariable("taxTotal", BillingRules.format((BigDecimal) doc.get("tax_total"), currency));
        ctx.setVariable("grossTotal", BillingRules.format((BigDecimal) doc.get("gross_total"), currency));
        ctx.setVariable("amountInWords", BillingRules.inWords((BigDecimal) doc.get("gross_total"), currency));

        String html = templates.process("billing-document", ctx);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.withHtmlContent(html, null);
            builder.toStream(out);
            builder.run();
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("The billing PDF could not be rendered.", e);
        }
    }

    /** Label / value lines of the issuing entity's payment details (only the ones that are set). */
    static List<Map<String, Object>> payTo(Map<String, Object> e) {
        List<Map<String, Object>> out = new ArrayList<>();
        String[][] fields = {{"Account name", "bank_account_name"}, {"Bank", "bank_name"}, {"Account number", "bank_account_number"},
                {"IFSC", "bank_ifsc"}, {"IBAN", "bank_iban"}, {"SWIFT / BIC", "bank_swift"}, {"UPI ID", "upi_id"}, {"Note", "payment_note"}};
        for (String[] f : fields) {
            Object v = e.get(f[1]);
            if (v != null && !String.valueOf(v).isBlank()) out.add(Map.of("label", f[0], "value", String.valueOf(v)));
        }
        if (!out.isEmpty() && out.stream().noneMatch(m -> "Account name".equals(m.get("label"))))
            out.add(0, Map.of("label", "Account name", "value", String.valueOf(e.get("legal_name"))));
        return out;
    }

    private static String state(String code) {
        return code == null ? null : code + " - " + STATES.getOrDefault(code, "Unknown");
    }

    private static String date(Object o) {
        if (o == null) return null;
        LocalDate d = o instanceof Date s ? s.toLocalDate() : o instanceof LocalDate l ? l : LocalDate.parse(String.valueOf(o));
        return DATE.format(d);
    }

    private static String join(Object... parts) {
        StringBuilder sb = new StringBuilder();
        for (Object p : parts) if (p != null && !String.valueOf(p).isBlank()) sb.append(sb.length() > 0 ? ", " : "").append(p);
        return sb.toString();
    }

    private static boolean truthy(Object v) { return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() == 1); }
}
