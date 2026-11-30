package com.leads.it.matrix;

/** Plan D3 row types. The ones marked "parked" need 01 Part B and are not generated yet. */
public enum RowType {
    /** Control row: the persona on its own branch must succeed, so a denial is never just a broken request. */
    ALLOWED,
    /** No token. */
    ANON,
    /** Any org-A persona -> org-B record / companyId / branchId. */
    X_ORG,
    /** COMPANY_MGR (A1) -> company A2. */
    X_COMPANY,
    /** BRANCH_MGR (A1a) -> branch A1b. */
    X_BRANCH,
    /** BRANCH_MGR (A1a) -> a company-wide record or report of its own company (F-1). */
    X_COMPANY_WIDE,
    /** Parked until D14 (roles.data_scope, Part B item 8). */
    OWN_RECORD, OWN_LIST, OWN_AGG, OWN_WRITE,
    /** ORG_ADMIN of org S (SUSPENDED) / P (PAST_DUE past grace) on its own branch: writes blocked, reads allowed. */
    STATE,
    /** A persona without the right, on its OWN data (e.g. an agent creating users, a branch manager reading the org summary). */
    CFG_SCOPE,
    /** Module 21 (Step 6.7): a PLATFORM_ADMIN's platform-realm token (no support session) on a tenant endpoint: 401. */
    PLATFORM_TOKEN,
    /** Module 21 (Step 6.7): the legacy tenant-realm super-admin with platform.realm ON and no break-glass: 401. */
    LEGACY_SUPER
}
