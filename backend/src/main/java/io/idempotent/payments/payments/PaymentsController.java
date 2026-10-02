package io.idempotent.payments.payments;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** HTTP mapping only. Every decision lives in {@link PaymentsService}. */
@RestController
@RequestMapping("/payments")
public class PaymentsController {

    private static final int BODY_LIMIT = 1_048_576;

    private final PaymentsService payments;
    private final JsonMapper json;

    public PaymentsController(PaymentsService payments, JsonMapper json) {
        this.payments = payments;
        this.json = json;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> create(
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            HttpServletRequest request) throws IOException {

        // The hash must cover the bytes the client actually sent. Re-serialising
        // a bound object would produce different bytes for the same request and
        // make the fingerprint check meaningless, so the body is read raw.
        byte[] raw = request.getInputStream().readNBytes(BODY_LIMIT + 1);
        if (raw.length > BODY_LIMIT) {
            return error(HttpStatus.CONTENT_TOO_LARGE, "request body exceeds 1 MiB");
        }

        // Validation runs before the header check, matching the original
        // contract: a malformed body is a 400 whether or not the key is present.
        CreatePaymentRequest dto = CreatePaymentRequest.parse(raw, json);

        if (key == null || key.isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "missing Idempotency-Key header");
        }

        return switch (payments.create(key.strip(), raw, dto)) {
            case Outcome.Created created -> ResponseEntity.status(created.code())
                    .header("Idempotency-Replayed", "false")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(bytes(created.body()));

            // Sent as the stored bytes so they match the original response
            // exactly rather than being re-marshalled.
            case Outcome.Replayed replayed -> ResponseEntity.status(replayed.code())
                    .header("Idempotency-Replayed", "true")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(bytes(replayed.body()));

            // There is no stored response yet. Returning 200 with an empty body
            // here is the classic data-loss bug wearing a success code.
            case Outcome.InProgress ignored -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("Retry-After", "1")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsBytes(
                            Map.of("error", "request with this idempotency key is still in flight")));

            case Outcome.Mismatch ignored -> ResponseEntity.status(422)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsBytes(
                            Map.of("error", "idempotency key reused with a different payload")));
        };
    }

    @ExceptionHandler(InvalidPaymentException.class)
    ResponseEntity<byte[]> invalid(InvalidPaymentException e) {
        return error(HttpStatus.BAD_REQUEST, e.violations());
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Object message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("statusCode", status.value());
        body.put("error", status.getReasonPhrase());
        body.put("message", message);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsBytes(body));
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
