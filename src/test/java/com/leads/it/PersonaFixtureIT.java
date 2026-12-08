package com.leads.it;

import com.leads.it.fixture.Persona;
import com.leads.it.fixture.Slot;
import com.leads.it.matrix.EndpointCatalog;
import com.leads.model.entity.*;
import com.leads.model.enums.RoleLevel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Harness self-tests (01 §7): the fixture is what D3 says it is, and discovery sees every endpoint. */
class PersonaFixtureIT extends AbstractIntegrationTest {

    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @Autowired jakarta.persistence.EntityManager em;

    @Test
    void twoOrgsTwoCompaniesTwoBranchesWithDistinctIds() {
        Set<Long> branches = new HashSet<>(), companies = new HashSet<>();
        for (Slot s : Slot.values()) { branches.add(fixture.branch(s)); companies.add(fixture.company(s)); }
        // A and B: 2 companies x 2 branches each; S and P (STATE rows): 1 x 1 each.
        assertEquals(10, branches.size());
        assertEquals(6, companies.size());
        assertNotEquals(fixture.org('A'), fixture.org('B'));
        fixture.inTx(() -> {
            assertEquals(com.leads.model.enums.OrganizationStatus.ACTIVE, em.find(Organization.class, fixture.org('A')).getStatus());
            assertEquals(com.leads.model.enums.OrganizationStatus.ACTIVE, em.find(Organization.class, fixture.org('B')).getStatus());
            assertEquals(com.leads.model.enums.OrganizationStatus.SUSPENDED, em.find(Organization.class, fixture.org('S')).getStatus());
            assertEquals(com.leads.model.enums.OrganizationStatus.PAST_DUE, em.find(Organization.class, fixture.org('P')).getStatus());
            return null;
        });
        fixture.inTx(() -> {
            for (Slot s : Slot.values()) {
                Lead lead = em.find(Lead.class, fixture.lead(s));
                assertEquals(fixture.branch(s), lead.getBranch().getId(), "lead " + s);
                assertEquals(fixture.company(s), lead.getCompany().getId(), "lead company " + s);
                assertEquals(fixture.org(s.org()), lead.getOrganization().getId(), "lead org " + s);
                assertEquals(fixture.branch(s), em.find(WhatsAppConversation.class, fixture.conversation(s)).getBranch().getId());
                assertEquals(fixture.branch(s), em.find(Broadcast.class, fixture.broadcast(s)).getBranch().getId());
                assertNull(em.find(Broadcast.class, fixture.companyWideBroadcast(s)).getBranch(), "company-wide broadcast " + s);
            }
            return null;
        });
    }

    @Test
    void personasHaveTheD3Scopes() {
        fixture.inTx(() -> {
            for (char o : new char[]{'A', 'B'}) {
                Slot home = com.leads.it.fixture.TenantFixture.home(o);
                for (Persona p : Persona.values()) {
                    User u = em.find(User.class, fixture.user(o, p));
                    assertEquals(fixture.org(o), u.getOrganization().getId(), p + " org");
                    assertEquals(p.level, u.getRole().getRoleLevel(), p + " level");
                    assertFalse(Boolean.TRUE.equals(u.getIsSuperAdmin()), p + " must not be super admin");
                    assertNotNull(fixture.token(o, p), p + " token");
                    switch (p) {
                        case ORG_ADMIN -> assertTrue(u.getAllowedCompanies().isEmpty() && u.getAllowedBranches().isEmpty());
                        case COMPANY_MGR -> assertEquals(Set.of(fixture.company(home)), ids(u.getAllowedCompanies()));
                        // The home branch, plus only module 03's fresh branches (granted so tenant-admin
                        // ALLOWED rows can act on them): never another fixture slot's branch.
                        default -> {
                            assertTrue(ids(u.getAllowedBranches()).contains(fixture.branch(home)), p + " home branch");
                            u.getAllowedBranches().stream().filter(b -> !b.getId().equals(fixture.branch(home)))
                                    .forEach(b -> assertTrue(b.getCode().startsWith("IT-FB-"), p + " has extra branch " + b.getCode()));
                        }
                    }
                }
            }
            assertEquals(RoleLevel.ORGANIZATION, Persona.ORG_ADMIN.level);
            return null;
        });
    }

    @Test
    void discoveryFindsEveryApplicationEndpoint() {
        // 01 §7 / plan D3: 188 mappings at v3.1, + GET /me/feature-flags (Step 5.1) = 189. When an endpoint is added or removed, update
        // this number together with the matrix rows or the pending list.
        // Module 02 P2 (Step 6.1): + POST /auth/refresh, /auth/logout, /public/password-reset(/confirm) = 193 (exempt-endpoints.txt).
        // Step 6.2: + POST /email/webhook/bounce = 194.
        // Step 6.3: + POST /public/csp-report = 195. Step 6.4: + 11 (invitations 3 + 2 public, security settings 2,
        // exports 3 + 1 public download) = 206. Step 6.6: + 8 platform realm (exempt) + support-sessions = 215.
        // Step 6.7: + 16 platform (tenants 6, announcements 4, flags 4, AI rates 2; exempt) + GET /me/announcements = 232.
        // Step 6.9a: + 4 public sign-up / legal (exempt) + POST /me/legal-acceptances = 237.
        // Step 7.1: + 7 platform plan endpoints (exempt) + GET /me/entitlements = 245.
        // Step 7.3b: + 2 platform data-key endpoints (exempt) = 247.
        // Step 7.4: + GET /whatsapp/configs/{id}/setup (matrix rows) = 248.
        // Step 7.5: + 4 WhatsApp cost endpoints (matrix rows) + 3 platform rate-card endpoints (exempt) = 255.
        // Step 7.2: + 6 tenant billing endpoints (matrix rows) + 18 platform billing endpoints (exempt) = 279.
        // Step 7.2 part B: + 5 platform billing endpoints (payments, events, job runs) + the payment webhook (exempt) = 285.
        // Step 7.3: + GET /billing/plans (matrix rows) + PUT /platform/plans/{code} (exempt) = 287.
        // Step 8.1: + 6 logo upload / delete + GET /tenant/reference-data (matrix rows) + GET /public/logos/{kind}/{id} (exempt) = 295.
        // Step 8.2: + GET /tenant/audit (matrix rows) + GET /public/tenants/{slug}/branding (exempt) = 297.
        // Module 22 manual checkout: + 4 tenant /billing/plan-requests endpoints (matrix rows) + 2 platform (exempt) = 303.
        // Module 21 P3 platform settings: + 3 /platform/settings + GET /public/signup/status (all exempt) = 307.
        assertEquals(307, EndpointCatalog.discover(mappings).size());
    }


    private static Set<Long> ids(Set<?> entities) {
        Set<Long> out = new HashSet<>();
        for (Object e : entities) out.add(e instanceof Company c ? c.getId() : ((Branch) e).getId());
        return out;
    }
}
