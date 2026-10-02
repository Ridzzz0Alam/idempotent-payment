package io.idempotent.payments.payments;

import java.util.List;

/** The request body failed validation. Mapped to 400 by the controller. */
public class InvalidPaymentException extends RuntimeException {

    private final List<String> violations;

    public InvalidPaymentException(List<String> violations) {
        super(String.join("; ", violations));
        this.violations = List.copyOf(violations);
    }

    public List<String> violations() {
        return violations;
    }
}
