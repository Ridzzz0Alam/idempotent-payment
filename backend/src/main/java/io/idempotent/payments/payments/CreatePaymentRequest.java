package io.idempotent.payments.payments;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A validated payment request.
 *
 * Validation is strict on purpose and done by hand rather than through data
 * binding: no unknown properties, no "4200" coerced into 4200, no 4200.5
 * truncated into 4200. Anything Jackson would quietly repair is rejected, so
 * what passes validation is exactly what the client meant.
 */
public record CreatePaymentRequest(long amount, String currency, String reference) {

    private static final Set<String> PROPERTIES = Set.of("amount", "currency", "reference");

    public static CreatePaymentRequest parse(byte[] raw, JsonMapper json) {
        Object root;
        try {
            root = json.readValue(raw, Object.class);
        } catch (JacksonException e) {
            throw new InvalidPaymentException(List.of("body must be valid JSON"));
        }
        if (!(root instanceof Map<?, ?> fields)) {
            throw new InvalidPaymentException(List.of("body must be a JSON object"));
        }

        List<String> violations = new ArrayList<>();
        for (Object name : fields.keySet()) {
            if (!PROPERTIES.contains(name)) violations.add("property " + name + " should not exist");
        }

        long amount = 0;
        Object rawAmount = fields.get("amount");
        if (rawAmount instanceof Integer || rawAmount instanceof Long) {
            amount = ((Number) rawAmount).longValue();
            if (amount <= 0) violations.add("amount must be a positive number");
        } else if (rawAmount instanceof BigInteger) {
            violations.add("amount is out of range");
        } else {
            violations.add("amount must be an integer number");
        }

        String currency = null;
        if (fields.get("currency") instanceof String s) {
            currency = s;
            if (s.length() != 3) violations.add("currency must be exactly 3 characters");
        } else {
            violations.add("currency must be a string");
        }

        String reference = null;
        if (fields.get("reference") instanceof String s) {
            reference = s;
            if (s.isEmpty() || s.length() > 200) {
                violations.add("reference must be between 1 and 200 characters");
            }
        } else {
            violations.add("reference must be a string");
        }

        if (!violations.isEmpty()) throw new InvalidPaymentException(violations);
        return new CreatePaymentRequest(amount, currency, reference);
    }
}
