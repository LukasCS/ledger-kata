package kata.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

import kata.ledger.Model.Audit;
import kata.ledger.Model.Outcome;
import kata.ledger.Model.Refused;
import kata.ledger.Model.State;
import kata.ledger.Model.Transfer;
import kata.ledger.Model.TransferRequest;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /api/transfers   header Idempotency-Key, body {"from", "to", "amount"}
 *     201 carried out      409 not enough money (also remembered under the key)
 *     The same key and body again: the first answer, with the header Idempotent-Replayed: true. Nothing moves.
 *     422 the same key with a different body      400 a bad request      404 an account that does not exist
 *     503 the database stopped the request (a deadlock, only seen in naive mode); nothing was kept
 * GET  /api/state       accounts, the last transfers, the audit
 * GET  /api/audit       only the audit
 */
@RestController
@RequestMapping("/api")
public class Api {
    public static final long MOST = 1_000_000_000L;
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{8,80}");
    private static final Pattern ACCOUNT = Pattern.compile("[a-z0-9-]{1,40}");

    private final Ledger ledger;

    public Api(Ledger ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/transfers")
    public ResponseEntity<Transfer> transfer(@RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody TransferRequest request) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new Refused(400, "a transfer needs the header Idempotency-Key: 8 to 80 letters, digits, dots, dashes, colons or underscores");
        }
        if (request.from() == null || request.to() == null || !ACCOUNT.matcher(request.from()).matches() || !ACCOUNT.matcher(request.to()).matches()) {
            throw new Refused(400, "a transfer needs the accounts 'from' and 'to'");
        }
        if (request.from().equals(request.to())) {
            throw new Refused(400, "'from' and 'to' are the same account");
        }
        BigDecimal amount = request.amount();
        if (amount == null || amount.stripTrailingZeros().scale() > 0 || amount.compareTo(BigDecimal.ONE) < 0 || amount.compareTo(BigDecimal.valueOf(MOST)) > 0) {
            throw new Refused(400, "an amount is a whole number of pesos from 1 to 1,000,000,000");
        }
        Outcome outcome = ledger.transfer(key, request.from(), request.to(), amount.longValueExact());
        boolean posted = outcome.transfer().status().equals("POSTED");
        return ResponseEntity.status(posted ? 201 : 409).header("Idempotent-Replayed", String.valueOf(outcome.replayed())).body(outcome.transfer());
    }

    @GetMapping("/state")
    public State state() {
        return new State(ledger.mode(), Instant.now().toString(), ledger.accounts(), ledger.recent(12), ledger.audit());
    }

    @GetMapping("/audit")
    public Audit audit() {
        return ledger.audit();
    }

    @ExceptionHandler(Refused.class)
    public ResponseEntity<Map<String, String>> refused(Refused refused) {
        return ResponseEntity.status(refused.status()).body(Map.of("error", refused.getMessage()));
    }

    /** The database stopped this request to break a deadlock. Nothing of it was kept, so sending it again is right. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    public ResponseEntity<Map<String, String>> stopped(ConcurrencyFailureException stopped) {
        return ResponseEntity.status(503).header("Retry-After", "1").body(Map.of("error", "the database stopped this request; send it again with the same key"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException unreadable) {
        return ResponseEntity.status(400).body(Map.of("error", "the body is not the JSON of a transfer"));
    }
}
