# Runbook: tenant branding and the single frontend build (module 24 P4, Step 8.2)

| Piece | Where |
|---|---|
| Switch | flag `branding.runtime` (V52), default **OFF**, per organization |
| Fields | `organizations.display_name`, `primary_color`, `accent_color`, `login_message` (V116); org admins edit them in Tenant admin > Organization (shown while the flag is on) or `PUT /tenant/organizations/{id}` |
| Login address | `/t/{slug}/login` on any host; `{slug}.<appDomain>` once `APP_DOMAIN` is set in the frontend container |
| Public endpoint | `GET /public/tenants/{slug}/branding`: display fields only, cached 5 min; unknown, flag-off, suspended and cancelled tenants all get the same default answer |
| Slug check | `X-Tenant-Slug` on API calls; with the flag on for the token's org, another slug is refused (403 `FORBIDDEN`, D4); never used to grant access |
| Audit log | `GET /tenant/audit` (org admins, own org; days in the org's timezone); frontend page `/audit-log`, linked from Security & Data |
| Product name | `PRODUCT_NAME` in the frontend container (default WiseNquire) |

## Turning branding on for a tenant
1. The org admin fills display name, colours (`#rrggbb`) and an optional login message; uploads the logo (needs `tenant.logo_storage` for a URL logo).
2. Platform console > Feature flags > `branding.runtime` > override ON for the org.
3. Send the users their address: `https://<frontend>/t/<slug>/login` (shown under the branding fields).
4. Changes show within 5 minutes (endpoint cache); the app applies colours at the next sign-in or reload.

## Checks
- `curl -s https://<api>/api/v1/public/tenants/<slug>/branding` → the display fields, or all null for the default brand.
- Staging: `deploy/staging/scripts/e2e-branding.sh` (two tenants, one build; Playwright).

## Rollback
Flag off for the org: the default brand, no slug check. The V116 columns stay (additive). Every user can always sign in at `/login`.

## Pending
- Token storage Stage B (HttpOnly refresh cookie + CSRF): needs the frontend and API on the same site; decide with the SaaS domain.
- `Feature.WHITE_LABEL` (custom colours only on higher plans) is not enforced while the paid plans are DRAFT.
