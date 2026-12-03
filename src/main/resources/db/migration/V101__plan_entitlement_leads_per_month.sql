-- Module 06 P3 (Step 7.6), in module 22's block (plan_entitlements is its table, V95): the limit key "leads_per_month"
-- (leads created in each company's calendar month, D15). Every plan gets it unlimited (NULL): a key a plan lacks would
-- be denied. The owner sets real limits on the paid plans. Enforced only with billing.enforce on (else shadow mode).
INSERT INTO plan_entitlements (plan_id, entitlement_key, kind, enabled, limit_value)
SELECT p.id, 'leads_per_month', 'LIMIT', b'1', NULL FROM plans p
WHERE NOT EXISTS (SELECT 1 FROM plan_entitlements e WHERE e.plan_id = p.id AND e.entitlement_key = 'leads_per_month');
