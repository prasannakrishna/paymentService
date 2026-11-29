package com.bhagwat.scm.paymentService.dto.wallet;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/** A way a customer can pay. Today only the customer's Commart wallet; saved Cashfree instruments can be added later. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PaymentMethodDto {
    private String methodId;
    private String type;          // WALLET
    private String displayLabel;
    @JsonProperty("isDefault")
    private boolean isDefault;
    private BigDecimal balance;
    private String currency;
    private String status;
}
