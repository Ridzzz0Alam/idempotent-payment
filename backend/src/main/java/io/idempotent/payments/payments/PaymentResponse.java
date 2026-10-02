package io.idempotent.payments.payments;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/** The body returned for a created payment, and stored verbatim for replays. */
@JsonPropertyOrder({"payment_id", "amount", "currency", "reference", "status", "created_at"})
public record PaymentResponse(
        @JsonProperty("payment_id") UUID paymentId,
        @JsonProperty("amount") long amount,
        @JsonProperty("currency") String currency,
        @JsonProperty("reference") String reference,
        @JsonProperty("status") String status,
        @JsonProperty("created_at") String createdAt) {

    // Always three fractional digits and a literal Z, e.g.
    // 2026-01-01T00:00:00.000Z. Instant.toString() drops trailing zeros.
    private static final DateTimeFormatter ISO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    static PaymentResponse succeeded(CreatePaymentRequest request, Instant createdAt) {
        return new PaymentResponse(
                UUID.randomUUID(),
                request.amount(),
                request.currency(),
                request.reference(),
                "succeeded",
                ISO_MILLIS.format(createdAt));
    }
}
