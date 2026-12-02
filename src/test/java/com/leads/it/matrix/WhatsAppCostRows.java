package com.leads.it.matrix;

import com.leads.it.fixture.Persona;

import java.util.List;

import static com.leads.it.matrix.BroadcastRows.str;
import static com.leads.it.matrix.EndpointSpec.Scope.BRANCH;
import static com.leads.it.matrix.EndpointSpec.Scope.COMPANY_WIDE;
import static com.leads.it.matrix.EndpointSpec.Scope.ORG;
import static com.leads.it.matrix.EndpointSpec.json;
import static com.leads.it.matrix.EndpointSpec.withJson;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Module 23 P3 (Step 7.5): the WhatsApp cost endpoints. Every persona has REPORTS_ANALYTICS:VIEW in the fixture, so
 * the company view is open to all of them at home (the OWN refusal needs own_scope.enforced, which the matrix orgs
 * keep off; WhatsAppCostDisplayIT covers it). The organization view is for org admins; the settings are company-wide
 * and need COMPANY_BRANCH_SETTINGS, which the agents do not have.
 */
final class WhatsAppCostRows {

    private static final Persona[] MANAGERS = {Persona.ORG_ADMIN, Persona.COMPANY_MGR, Persona.BRANCH_MGR};
    private static final Persona[] AGENTS = {Persona.AGENT_OWN_1, Persona.AGENT_OWN_2};

    static List<EndpointSpec> specs() {
        return List.of(
                EndpointSpec.of("GET /whatsapp/costs", BRANCH, (f, s, p) -> get("/whatsapp/costs")
                        .param("companyId", str(f.company(s))).param("branchId", str(f.branch(s))).param("groupBy", "category")),
                EndpointSpec.of("GET /whatsapp/costs/organization", ORG, (f, s, p) -> get("/whatsapp/costs/organization")
                        .param("organizationId", str(f.org(s.org()))))
                        .onlyFor(Persona.ORG_ADMIN).deniedFor(Persona.COMPANY_MGR, Persona.BRANCH_MGR, Persona.AGENT_OWN_1),
                EndpointSpec.of("GET /whatsapp/cost-settings", COMPANY_WIDE, (f, s, p) -> get("/whatsapp/cost-settings")
                        .param("companyId", str(f.company(s))))
                        .onlyFor(MANAGERS).deniedFor(AGENTS),
                EndpointSpec.of("PUT /whatsapp/cost-settings", COMPANY_WIDE, (f, s, p) -> withJson(put("/whatsapp/cost-settings")
                        .param("companyId", str(f.company(s))), json("alertThreshold", 1000, "sendLimitEnabled", false)))
                        .onlyFor(MANAGERS).deniedFor(AGENTS));
    }

    private WhatsAppCostRows() { }
}
