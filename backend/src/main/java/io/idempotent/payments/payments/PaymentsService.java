package io.idempotent.payments.payments;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;

@Service
public class PaymentsService {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;

    public PaymentsService(JdbcClient jdbc, TransactionTemplate transactions, JsonMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    /**
     * Claims the idempotency key by inserting it, and treats the resulting
     * conflict as the answer rather than asking a question first.
     *
     * The claim and the payment insert share one transaction. That is the whole
     * design. Because they commit together, there is no window in which a key
     * exists without its payment, or a payment without its key.
     */
    public Outcome create(String key, byte[] rawBody, CreatePaymentRequest request) {
        String hash = sha256Hex(rawBody);

        Outcome outcome = transactions.execute(status -> {
            // ---- CLAIM ---------------------------------------------------------
            // The PRIMARY KEY on idempotency_keys.key decides who wins. Zero rows
            // back means someone else owns the key; one row means we do.
            Optional<String> claimed = jdbc.sql("""
                            INSERT INTO idempotency_keys (key, request_hash, status)
                            VALUES (:key, :hash, 'in_progress')
                            ON CONFLICT (key) DO NOTHING
                            RETURNING key
                            """)
                    .param("key", key)
                    .param("hash", hash)
                    .query(String.class)
                    .optional();

            if (claimed.isEmpty()) {
                // Someone else owns this key. Nothing here is ours to roll back, and
                // the read has to happen outside this transaction to see their commit.
                return null;
            }

            // ---- WINNER --------------------------------------------------------
            // Millisecond precision so the row and the response agree exactly.
            Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            PaymentResponse response = PaymentResponse.succeeded(request, createdAt);
            String body = json.writeValueAsString(response);

            jdbc.sql("""
                            INSERT INTO payments (id, idempotency_key, amount, currency, reference, created_at)
                            VALUES (:id, :key, :amount, :currency, :reference, :createdAt)
                            """)
                    .param("id", response.paymentId())
                    .param("key", key)
                    .param("amount", response.amount())
                    .param("currency", response.currency())
                    .param("reference", response.reference())
                    .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                    .update();

            // Store the exact bytes returned to this caller, so every later replay
            // is byte-identical rather than regenerated from the row.
            jdbc.sql("""
                            UPDATE idempotency_keys
                               SET status = 'completed', response_code = 201, response_body = :body
                             WHERE key = :key
                            """)
                    .param("body", body)
                    .param("key", key)
                    .update();

            // Payment and key become visible in the same instant.
            return new Outcome.Created(201, body);
        });

        return outcome != null ? outcome : replay(key, hash);
    }

    /** Serves a request whose key was already claimed by someone else. */
    private Outcome replay(String key, String hash) {
        Optional<KeyRow> found = jdbc.sql("""
                        SELECT request_hash, status, response_code, response_body
                          FROM idempotency_keys
                         WHERE key = :key
                        """)
                .param("key", key)
                .query((rs, n) -> new KeyRow(
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        rs.getObject("response_code", Integer.class),
                        rs.getString("response_body")))
                .optional();

        // The claim conflicted but the row is invisible, so the winner is holding
        // an uncommitted insert. There is no stored response to return yet.
        if (found.isEmpty()) return new Outcome.InProgress();

        KeyRow row = found.get();
        if (!row.requestHash().equals(hash)) return new Outcome.Mismatch();
        if (!"completed".equals(row.status())) return new Outcome.InProgress();

        return new Outcome.Replayed(
                row.responseCode() != null ? row.responseCode() : 201,
                row.responseBody() != null ? row.responseBody() : "");
    }

    private record KeyRow(String requestHash, String status, Integer responseCode, String responseBody) {}

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JVM", e);
        }
    }
}
