package com.leads.it.matrix;

import com.leads.it.fixture.Persona;

import java.util.List;

import static com.leads.it.matrix.BroadcastRows.str;
import static com.leads.it.matrix.EndpointSpec.Scope.ORG;
import static com.leads.it.matrix.EndpointSpec.json;
import static com.leads.it.matrix.EndpointSpec.withJson;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Module 22 P3 (Step 7.2): the tenant billing endpoints. Organization scope: reads need the org admin or BILLING:VIEW
 * (no fixture role has it), the profile write the org admin. Invoice and credit-note PDFs use each org's fixture
 * documents (TenantFixture.billingDocuments).
 */
final class BillingRows {

    private static final Persona[] OTHERS = {Persona.COMPANY_MGR, Persona.BRANCH_MGR, Persona.AGENT_OWN_1};

    static List<EndpointSpec> specs() {
        return List.of(
                EndpointSpec.of("GET /billing/profile", ORG, (f, s, p) -> get("/billing/profile").param("organizationId", str(f.org(s.org()))))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("PUT /billing/profile", ORG, (f, s, p) -> withJson(put("/billing/profile").param("organizationId", str(f.org(s.org()))),
                                json("legalName", "IT Billing " + s.org(), "country", "IN", "stateCode", "29", "address", "IT street")))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("GET /billing/plans", ORG, (f, s, p) -> get("/billing/plans").param("organizationId", str(f.org(s.org()))))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("GET /billing/invoices", ORG, (f, s, p) -> get("/billing/invoices").param("organizationId", str(f.org(s.org()))))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("GET /billing/invoices/{id}/pdf", ORG, (f, s, p) -> get("/billing/invoices/{id}/pdf", f.billingDocuments(s.org())[0]))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("GET /billing/credit-notes", ORG, (f, s, p) -> get("/billing/credit-notes").param("organizationId", str(f.org(s.org()))))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS),
                EndpointSpec.of("GET /billing/credit-notes/{id}/pdf", ORG, (f, s, p) -> get("/billing/credit-notes/{id}/pdf", f.billingDocuments(s.org())[1]))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(OTHERS));
    }

    private BillingRows() { }
}
