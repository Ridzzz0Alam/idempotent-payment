package io.idempotent.payments.payments;

/** What the service tells the controller. No HTTP concepts in the service. */
public sealed interface Outcome {

    /** This request won the claim and wrote the payment. */
    record Created(int code, String body) implements Outcome {}

    /** Someone else already wrote it; these are their exact response bytes. */
    record Replayed(int code, String body) implements Outcome {}

    /** The winner holds the key but has not committed. Retry shortly. */
    record InProgress() implements Outcome {}

    /** Same key, different payload. Replaying would discard their request. */
    record Mismatch() implements Outcome {}
}
