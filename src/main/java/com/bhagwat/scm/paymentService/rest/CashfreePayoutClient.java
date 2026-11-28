package com.bhagwat.scm.paymentService.rest;

import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferRequest;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferResponse;
import com.bhagwat.scm.paymentService.exception.PaymentGatewayException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Optional;

/**
 * Low-level HTTP client for the Cashfree Payouts API.
 *
 * Handles fund disbursement to bank accounts.
 * All errors are translated to {@link PaymentGatewayException}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CashfreePayoutClient implements PayoutGateway {

    @Qualifier("cashfreePayoutRestClient")
    private final RestClient cashfreePayoutRestClient;

    /**
     * Initiates a standard bank transfer via Cashfree Payouts.
     *
     * @param request payout request with beneficiary and amount
     * @return Cashfree response including {@code cfTransferId} and initial {@code transferStatus}
     */
    @Override
    public CfPayoutTransferResponse initiateTransfer(CfPayoutTransferRequest request) {
        log.info("Initiating Cashfree payout: transferId={} amount={} beneficiary={}",
                request.getTransferId(), request.getTransferAmount(),
                request.getBeneficiary() != null ? request.getBeneficiary().getBeneficiaryName() : "?");

        try {
            CfPayoutTransferResponse response = cashfreePayoutRestClient.post()
                    .uri("/standard-transfer")
                    .body(request)
                    .retrieve()
                    .onStatus(HttpStatusCode::is4xxClientError, (req, resp) -> {
                        String body = readBodySafely(resp);
                        log.error("Cashfree Payout 4xx: transferId={} status={} body={}",
                                request.getTransferId(), resp.getStatusCode(), body);
                        throw new PaymentGatewayException(
                                "Cashfree payout rejected: " + body,
                                HttpStatus.valueOf(resp.getStatusCode().value()));
                    })
                    .onStatus(HttpStatusCode::is5xxServerError, (req, resp) -> {
                        log.error("Cashfree Payout 5xx: transferId={}", request.getTransferId());
                        throw new PaymentGatewayException(
                                "Cashfree payout server error — please retry", HttpStatus.BAD_GATEWAY);
                    })
                    .body(CfPayoutTransferResponse.class);

            log.info("Cashfree payout accepted: transferId={} cfTransferId={} status={}",
                    request.getTransferId(),
                    response != null ? response.getCfTransferId() : null,
                    response != null ? response.getTransferStatus() : null);
            return response;

        } catch (PaymentGatewayException e) {
            throw e;
        } catch (RestClientException e) {
            log.error("Network error calling Cashfree Payout: transferId={}", request.getTransferId(), e);
            throw new PaymentGatewayException(
                    "Failed to reach Cashfree Payout gateway: " + e.getMessage(),
                    HttpStatus.SERVICE_UNAVAILABLE, e);
        }
    }

    /**
     * Fetches a transfer by our transfer id: {@code GET /standard-transfer?transfer_id=...}.
     * NOTE: the exact status endpoint/shape must be confirmed against the Cashfree Payouts account in use.
     * 404 means Cashfree never received the transfer.
     */
    @Override
    public Optional<CfPayoutTransferResponse> getTransferStatus(String transferId) {
        try {
            CfPayoutTransferResponse response = cashfreePayoutRestClient.get()
                    .uri(uri -> uri.path("/standard-transfer").queryParam("transfer_id", transferId).build())
                    .retrieve()
                    .onStatus(status -> status.value() == 404, (req, resp) -> { })
                    .onStatus(HttpStatusCode::is4xxClientError, (req, resp) -> {
                        throw new PaymentGatewayException("Cashfree payout status rejected: " + readBodySafely(resp),
                                HttpStatus.valueOf(resp.getStatusCode().value()));
                    })
                    .onStatus(HttpStatusCode::is5xxServerError, (req, resp) -> {
                        throw new PaymentGatewayException("Cashfree payout status server error", HttpStatus.BAD_GATEWAY);
                    })
                    .body(CfPayoutTransferResponse.class);
            return Optional.ofNullable(response).filter(r -> r.getTransferStatus() != null);
        } catch (PaymentGatewayException e) {
            throw e;
        } catch (RestClientException e) {
            throw new PaymentGatewayException("Failed to reach Cashfree Payout gateway: " + e.getMessage(),
                    HttpStatus.SERVICE_UNAVAILABLE, e);
        }
    }

    private String readBodySafely(org.springframework.http.client.ClientHttpResponse resp) {
        try {
            return new String(resp.getBody().readAllBytes());
        } catch (Exception e) {
            return "(could not read response body)";
        }
    }
}
