package com.leads.dto.delivery;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CompanyDeliverySettingsDto {
    private Long id;
    private Long companyId;
    private Boolean deliveryModuleEnabled;
    /** Module 09 P3 (Step 7.6): the plan includes DELIVERIES (or limits are not enforced yet). The module is usable when
     *  this AND deliveryModuleEnabled are true. */
    private Boolean planAllowsDeliveries;
    private Boolean requireApprovalForPostpone;
    private Boolean requireApprovalForClose;
    private Integer maxDeliveryAttempts;
}
