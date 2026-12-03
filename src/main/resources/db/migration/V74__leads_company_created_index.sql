-- Module 06 P3 (Step 7.6): the plan limit "leads_per_month" counts each company's leads created since the start of its
-- month (company_id = ? AND created_at >= ?) on every lead create. The existing (company_id, branch_id, created_at)
-- index cannot range on created_at without the branch. The plan rows for the key are in V101 (they need V95's tables:
-- on a new database Flyway applies V74 before V95).
CREATE INDEX idx_leads_company_created ON leads (company_id, created_at);
