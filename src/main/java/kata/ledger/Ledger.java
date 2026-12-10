package kata.ledger;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import kata.ledger.Model.Account;
import kata.ledger.Model.Audit;
import kata.ledger.Model.Outcome;
import kata.ledger.Model.Refused;
import kata.ledger.Model.Transfer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The ledger. One public way to move money: {@link #transfer}.
 *
 * Safe mode, all inside one database transaction:
 *   1. Claim the key by inserting the transfer row. The UNIQUE on the key makes a second request with the same key
 *      wait until the first one commits, and then insert nothing.
 *   2. Lock both accounts, always in the order of their ids, so two transfers in opposite directions cannot deadlock.
 *      The lock is the one a change of the balance needs (FOR NO KEY UPDATE); see the comment at the query.
 *   3. Check the balance, change both balances, write the two entries.
 * If anything fails, the transaction rolls back and the key is free again, so a retry carries the transfer out.
 */
@Service
public class Ledger {
    private static final RowMapper<Transfer> TRANSFER = (row, n) -> new Transfer(row.getString("id"), row.getString("client_key"), row.getString("from_account"),
            row.getString("to_account"), row.getLong("amount"), row.getString("status"), row.getString("reason"), row.getInt("replays"),
            row.getObject("created", OffsetDateTime.class).toString());
    private static final RowMapper<Account> ACCOUNT = (row, n) -> new Account(row.getString("id"), row.getLong("opening"), row.getLong("balance"));

    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final boolean safe;

    public Ledger(JdbcClient db, PlatformTransactionManager manager, @Value("${ledger.mode:safe}") String mode) {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.safe = !"naive".equals(mode);
    }

    public String mode() {
        return safe ? "safe" : "naive";
    }

    public Outcome transfer(String key, String from, String to, long amount) {
        return transaction.execute(status -> safe ? safely(key, from, to, amount) : naively(key, from, to, amount));
    }

    private Outcome safely(String key, String from, String to, long amount) {
        UUID id = UUID.randomUUID();
        int claimed = db.sql("""
                INSERT INTO transfer (id, idempotency_key, client_key, from_account, to_account, amount, status)
                SELECT ?, ?, ?, ?, ?, ?, 'PENDING' WHERE EXISTS (SELECT 1 FROM account WHERE id = ?) AND EXISTS (SELECT 1 FROM account WHERE id = ?)
                ON CONFLICT (idempotency_key) DO NOTHING""").params(id, key, key, from, to, amount, from, to).update();
        if (claimed == 0) {
            Transfer before = db.sql("SELECT * FROM transfer WHERE idempotency_key = ?").param(key).query(TRANSFER).optional()
                    .orElseThrow(() -> new Refused(404, "no such account"));
            if (!before.from().equals(from) || !before.to().equals(to) || before.amount() != amount) {
                throw new Refused(422, "this key was already used for a different transfer");
            }
            db.sql("UPDATE transfer SET replays = replays + 1 WHERE idempotency_key = ?").param(key).update();
            return new Outcome(before, true);
        }
        long available = 0;
        // FOR NO KEY UPDATE, not FOR UPDATE: the insert above already holds a foreign-key lock on both accounts, and so does
        // every other transfer on the same pair. FOR UPDATE would wait for those, and they for this one: a deadlock.
        for (Account account : db.sql("SELECT * FROM account WHERE id IN (?, ?) ORDER BY id FOR NO KEY UPDATE").params(from, to).query(ACCOUNT).list()) {
            if (account.id().equals(from)) {
                available = account.balance();
            }
        }
        if (available < amount) {
            // Remembered under its key like a success: the same request again gets the same "no", also after a deposit.
            return new Outcome(finish(id, "REJECTED", "not enough money"), false);
        }
        db.sql("UPDATE account SET balance = balance - ? WHERE id = ?").params(amount, from).update();
        db.sql("UPDATE account SET balance = balance + ? WHERE id = ?").params(amount, to).update();
        entries(id, from, to, amount);
        return new Outcome(finish(id, "POSTED", null), false);
    }

    /** What a first version often looks like: no key, and "read the balance, then write the new one". */
    private Outcome naively(String key, String from, String to, long amount) {
        UUID id = UUID.randomUUID();
        long fromBalance = balance(from);
        long toBalance = balance(to);
        db.sql("INSERT INTO transfer (id, idempotency_key, client_key, from_account, to_account, amount, status) VALUES (?, ?, ?, ?, ?, ?, 'PENDING')")
                .params(id, key + "#" + id, key, from, to, amount).update();
        if (fromBalance < amount) {
            return new Outcome(finish(id, "REJECTED", "not enough money"), false);
        }
        db.sql("UPDATE account SET balance = ? WHERE id = ?").params(fromBalance - amount, from).update();
        db.sql("UPDATE account SET balance = ? WHERE id = ?").params(toBalance + amount, to).update();
        entries(id, from, to, amount);
        return new Outcome(finish(id, "POSTED", null), false);
    }

    private long balance(String account) {
        return db.sql("SELECT balance FROM account WHERE id = ?").param(account).query(Long.class).optional().orElseThrow(() -> new Refused(404, "no such account"));
    }

    private void entries(UUID id, String from, String to, long amount) {
        db.sql("INSERT INTO entry (transfer_id, account_id, amount) VALUES (?, ?, ?), (?, ?, ?)").params(id, from, -amount, id, to, amount).update();
    }

    private Transfer finish(UUID id, String status, String reason) {
        db.sql("UPDATE transfer SET status = ?, reason = ? WHERE id = ?").params(status, reason, id).update();
        return db.sql("SELECT * FROM transfer WHERE id = ?").param(id).query(TRANSFER).single();
    }

    public List<Account> accounts() {
        return db.sql("SELECT * FROM account ORDER BY id").query(ACCOUNT).list();
    }

    public List<Transfer> recent(int howMany) {
        return db.sql("SELECT * FROM transfer WHERE status <> 'PENDING' ORDER BY seq DESC LIMIT ?").param(howMany).query(TRANSFER).list();
    }

    public Audit audit() {
        long posted = count("SELECT COUNT(*) FROM transfer WHERE status = 'POSTED'");
        long rejected = count("SELECT COUNT(*) FROM transfer WHERE status = 'REJECTED'");
        long replays = count("SELECT COALESCE(SUM(replays), 0) FROM transfer");
        long now = count("SELECT COALESCE(SUM(balance), 0) FROM account");
        long opening = count("SELECT COALESCE(SUM(opening), 0) FROM account");
        long paidTwice = count("SELECT COUNT(*) FROM (SELECT client_key FROM transfer WHERE status = 'POSTED' GROUP BY client_key HAVING COUNT(*) > 1) AS twice");
        long movedTwice = count("SELECT COALESCE(SUM(extra), 0) FROM (SELECT (COUNT(*) - 1) * MIN(amount) AS extra FROM transfer WHERE status = 'POSTED' GROUP BY client_key HAVING COUNT(*) > 1) AS twice");
        long balancesOff = count("SELECT COUNT(*) FROM account a WHERE a.balance <> a.opening + COALESCE((SELECT SUM(e.amount) FROM entry e WHERE e.account_id = a.id), 0)");
        long negative = count("SELECT COUNT(*) FROM account WHERE balance < 0");
        long lopsided = count("SELECT COUNT(*) FROM (SELECT transfer_id FROM entry GROUP BY transfer_id HAVING SUM(amount) <> 0 OR COUNT(*) <> 2) AS lopsided");
        boolean clean = now == opening && paidTwice == 0 && balancesOff == 0 && negative == 0 && lopsided == 0;
        return new Audit(posted, rejected, replays, now, opening, now - opening, paidTwice, movedTwice, balancesOff, negative, lopsided, clean);
    }

    private long count(String sql) {
        return db.sql(sql).query(Long.class).single();
    }

    /** Back to the opening balances with no transfers. Used by the tests and by the proof between runs. */
    public void reset() {
        transaction.executeWithoutResult(status -> {
            db.sql("DELETE FROM entry").update();
            db.sql("DELETE FROM transfer").update();
            db.sql("UPDATE account SET balance = opening").update();
        });
    }
}
