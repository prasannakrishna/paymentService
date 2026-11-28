package com.bhagwat.scm.paymentService.readmodel;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;
import org.springframework.data.mongodb.core.mapping.FieldType;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * MongoDB read model. Display and reporting only: never use these to decide whether a debit is allowed;
 * that check reads Postgres under a row lock.
 */
public final class Views {

    private Views() { }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Document("wallet_views")
    public static class WalletView {
        @Id private String walletId;
        private String walletType;
        /** customerId for individual wallets, orgId for enterprise wallets. */
        @Indexed private String ownerId;
        private String divisionId;
        private String name;
        private String customerEmail;
        private String customerPhone;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal balance;
        private String currency;
        private String status;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;
        private Long version;
        private Instant projectedAt;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Document("wallet_transfer_views")
    @CompoundIndexes({
            @CompoundIndex(name = "src_time", def = "{'sourceWalletId': 1, 'initiatedAt': -1}"),
            @CompoundIndex(name = "dst_time", def = "{'destinationWalletId': 1, 'initiatedAt': -1}"),
            @CompoundIndex(name = "status_time", def = "{'status': 1, 'initiatedAt': -1}")
    })
    public static class WalletTransferView {
        @Id private String transferId;
        private String idempotencyKey;
        private String transferType;
        private String sourceWalletId;
        private String sourceWalletType;
        private String sourceAccountNumber;
        private String sourceIfsc;
        private String sourceAccountName;
        private String destinationWalletId;
        private String destinationWalletType;
        private String destinationAccountNumber;
        private String destinationIfsc;
        private String destinationAccountName;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal amount;
        private String currency;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal fees;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal netAmount;
        private String status;
        private String failureReason;
        private String pgOrderId;
        private String cfPaymentId;
        private String cfPayoutId;
        private String bankReference;
        private String description;
        private String initiatedBy;
        private LocalDateTime initiatedAt;
        private LocalDateTime updatedAt;
        private Long version;
        private Instant projectedAt;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Document("wallet_transaction_views")
    @CompoundIndexes({
            @CompoundIndex(name = "wallet_time", def = "{'walletId': 1, 'walletType': 1, 'createdAt': -1}"),
            @CompoundIndex(name = "transfer", def = "{'transferId': 1}")
    })
    public static class WalletTransactionView {
        @Id private String transactionId;
        private String transferId;
        private String walletId;
        private String walletType;
        private String transactionType;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal amount;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal balanceBefore;
        @Field(targetType = FieldType.DECIMAL128) private BigDecimal balanceAfter;
        private String currency;
        private String description;
        private LocalDateTime createdAt;
        private Instant projectedAt;
    }
}
