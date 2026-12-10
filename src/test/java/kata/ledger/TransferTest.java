package kata.ledger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.testng.AbstractTestNGSpringContextTests;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** One request at a time: what a transfer does, and what the same key does the second time. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class TransferTest extends AbstractTestNGSpringContextTests {
    @Value("${local.server.port}")
    private int port;
    @Autowired
    private Ledger ledger;
    private Client client;

    @BeforeMethod
    public void fresh() {
        ledger.reset();
        client = new Client(port);
    }

    private long balance(String account) {
        return ledger.accounts().stream().filter(one -> one.id().equals(account)).findFirst().orElseThrow().balance();
    }

    private static String key() {
        return "test-" + UUID.randomUUID();
    }

    @Test
    public void aTransferMovesTheMoneyOnce() {
        Client.Answer answer = client.transfer(key(), "ana", "beto", 2500);
        assertEquals(answer.status(), 201);
        assertFalse(answer.replayed());
        assertEquals(answer.text("status"), "POSTED");
        assertEquals(balance("ana"), 97_500);
        assertEquals(balance("beto"), 102_500);
        assertTrue((Boolean) client.audit().get("clean"));
        assertEquals(client.number("posted"), 1);
    }

    @Test
    public void theSameRequestAgainGetsTheFirstAnswerAndMovesNothing() {
        String key = key();
        Client.Answer first = client.transfer(key, "ana", "beto", 2500);
        Client.Answer second = client.transfer(key, "ana", "beto", 2500);
        Client.Answer third = client.transfer(key, "ana", "beto", 2500);
        assertEquals(second.status(), 201);
        assertTrue(second.replayed());
        assertTrue(third.replayed());
        assertEquals(second.text("id"), first.text("id"));
        assertEquals(balance("ana"), 97_500);
        assertEquals(client.number("posted"), 1);
        assertEquals(client.number("replays"), 2);
    }

    @Test
    public void aNewKeyIsANewTransfer() {
        Client.Answer first = client.transfer(key(), "ana", "beto", 2500);
        Client.Answer second = client.transfer(key(), "ana", "beto", 2500);
        assertNotEquals(second.text("id"), first.text("id"));
        assertEquals(balance("ana"), 95_000);
    }

    @Test
    public void theSameKeyForADifferentTransferIsRefused() {
        String key = key();
        client.transfer(key, "ana", "beto", 2500);
        assertEquals(client.transfer(key, "ana", "beto", 2501).status(), 422);
        assertEquals(client.transfer(key, "ana", "caro", 2500).status(), 422);
        assertEquals(client.transfer(key, "dani", "beto", 2500).status(), 422);
        assertEquals(balance("ana"), 97_500);
        assertEquals(client.number("posted"), 1);
    }

    @Test
    public void notEnoughMoneyIsRefusedAndRememberedUnderItsKey() {
        String key = key();
        Client.Answer first = client.transfer(key, "ana", "beto", 100_001);
        assertEquals(first.status(), 409);
        assertEquals(first.text("reason"), "not enough money");
        assertEquals(balance("ana"), 100_000);
        // Ana gets money. The old request, sent again, must still be the old "no": its sender was told so.
        client.transfer(key(), "caro", "ana", 50_000);
        Client.Answer again = client.transfer(key, "ana", "beto", 100_001);
        assertEquals(again.status(), 409);
        assertTrue(again.replayed());
        assertEquals(balance("ana"), 150_000);
        assertEquals(client.number("rejected"), 1);
    }

    @Test
    public void anAccountCanBeEmptiedToExactlyZeroButNotBelow() {
        assertEquals(client.transfer(key(), "ana", "beto", 100_000).status(), 201);
        assertEquals(balance("ana"), 0);
        assertEquals(client.transfer(key(), "ana", "beto", 1).status(), 409);
        assertEquals(client.number("negativeBalances"), 0);
    }

    @DataProvider
    public Object[][] badRequests() {
        String good = "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":100}";
        return new Object[][] {
                {"no key", null, good, 400},
                {"a key that is too short", "abc", good, 400},
                {"a key with a space", "not a key at all", good, 400},
                {"a key of 81 characters", "k".repeat(81), good, 400},
                {"amount zero", key(), "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":0}", 400},
                {"a negative amount", key(), "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":-100}", 400},
                {"an amount with a fraction", key(), "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":10.5}", 400},
                {"an amount above the limit", key(), "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":1000000001}", 400},
                {"an amount as text", key(), "{\"from\":\"ana\",\"to\":\"beto\",\"amount\":\"lots\"}", 400},
                {"no amount", key(), "{\"from\":\"ana\",\"to\":\"beto\"}", 400},
                {"no sender", key(), "{\"to\":\"beto\",\"amount\":100}", 400},
                {"to oneself", key(), "{\"from\":\"ana\",\"to\":\"ana\",\"amount\":100}", 400},
                {"SQL in an account name", key(), "{\"from\":\"ana'; DROP TABLE account; --\",\"to\":\"beto\",\"amount\":100}", 400},
                {"not JSON", key(), "from ana to beto", 400},
                {"a sender that does not exist", key(), "{\"from\":\"zoe\",\"to\":\"beto\",\"amount\":100}", 404},
                {"a receiver that does not exist", key(), "{\"from\":\"ana\",\"to\":\"zoe\",\"amount\":100}", 404},
        };
    }

    @Test(dataProvider = "badRequests")
    public void aBadRequestIsRefusedAndChangesNothing(String what, String key, String body, int expected) {
        Client.Answer answer = client.send(key, body);
        assertEquals(answer.status(), expected, what);
        assertTrue(answer.body().containsKey("error"), what);
        assertEquals(client.number("posted") + client.number("rejected"), 0, what);
        assertEquals(balance("ana"), 100_000, what);
    }

    @Test
    public void aRefusedRequestDoesNotUseUpItsKey() {
        String key = key();
        assertEquals(client.transfer(key, "ana", "zoe", 100).status(), 404);
        assertEquals(client.transfer(key, "ana", "beto", 100).status(), 201);
    }
}
