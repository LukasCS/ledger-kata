package kata.ledger;

import java.math.BigDecimal;
import java.util.List;

/** What goes in and out of the ledger. */
public final class Model {
    private Model() {
    }

    public record Account(String id, long opening, long balance) {
    }

    /** The amount arrives as an exact decimal, so that 10.5 can be refused. Read into a Long it would silently become 10. */
    public record TransferRequest(String from, String to, BigDecimal amount) {
    }

    public record Transfer(String id, String key, String from, String to, long amount, String status, String reason, int replays, String at) {
    }

    /** A transfer and whether this request carried it out (false) or only got the stored answer of an earlier one (true). */
    public record Outcome(Transfer transfer, boolean replayed) {
    }

    /**
     * The audit. Every number is one SQL statement, so each is a consistent picture even while transfers run.
     * clean means: all of them are zero, and the money in all accounts is what was there at the start.
     */
    public record Audit(long posted, long rejected, long replays, long moneyNow, long moneyAtOpening, long moneyOff, long keysPaidTwice, long movedTwice,
                        long balancesOff, long negativeBalances, long lopsidedTransfers, boolean clean) {
    }

    public record State(String mode, String at, List<Account> accounts, List<Transfer> recent, Audit audit) {
    }

    /** A request the ledger refuses, with the HTTP status that says why. */
    public static class Refused extends RuntimeException {
        private final int status;

        public Refused(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
