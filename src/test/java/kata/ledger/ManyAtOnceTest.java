package kata.ledger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.testng.AbstractTestNGSpringContextTests;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * Many requests at the same moment. TestNG runs each "storm" method many times from a pool of threads;
 * the method after it looks at what is left in the database.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class ManyAtOnceTest extends AbstractTestNGSpringContextTests {
    private static final String[] PEOPLE = {"ana", "beto", "caro", "dani", "eli", "fede", "gabi", "hugo"};

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private Ledger ledger;
    private Client client;

    private final AtomicInteger carriedOut = new AtomicInteger();
    private final AtomicInteger replayed = new AtomicInteger();
    private final Set<String> ids = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sent = new AtomicInteger();
    private final AtomicInteger other = new AtomicInteger();

    @BeforeClass
    public void fresh() {
        ledger.reset();
        client = new Client(port);
    }

    private long balance(String account) {
        return ledger.accounts().stream().filter(one -> one.id().equals(account)).findFirst().orElseThrow().balance();
    }

    // ---- one key, sixty requests at once

    @Test(invocationCount = 60, threadPoolSize = 20)
    public void stormOneKey() {
        Client.Answer answer = client.transfer("storm-one-key", "ana", "beto", 700);
        assertEquals(answer.status(), 201);
        (answer.replayed() ? replayed : carriedOut).incrementAndGet();
        ids.add(answer.text("id"));
    }

    @Test(dependsOnMethods = "stormOneKey")
    public void sixtyRequestsWithOneKeyMovedTheMoneyOnce() {
        assertEquals(carriedOut.get(), 1, "requests that carried the transfer out");
        assertEquals(replayed.get(), 59, "requests that got the stored answer");
        assertEquals(ids.size(), 1, "all sixty answers name the same transfer");
        assertEquals(balance("ana"), 99_300);
        assertEquals(balance("beto"), 100_700);
        assertEquals(client.number("posted"), 1);
    }

    // ---- opposite directions: the classic deadlock, if accounts were locked in the order "from, then to"

    @Test(invocationCount = 300, threadPoolSize = 20, dependsOnMethods = "sixtyRequestsWithOneKeyMovedTheMoneyOnce")
    public void stormOppositeDirections() {
        int n = sent.incrementAndGet();
        Client.Answer answer = n % 2 == 0 ? client.transfer("opposite-" + n, "caro", "dani", 10) : client.transfer("opposite-" + n, "dani", "caro", 10);
        assertEquals(answer.status(), 201);
    }

    @Test(dependsOnMethods = "stormOppositeDirections")
    public void transfersInOppositeDirectionsAllWentThrough() {
        assertEquals(balance("caro"), 100_000);
        assertEquals(balance("dani"), 100_000);
        assertEquals(client.number("posted"), 301);
    }

    // ---- everything at once: random transfers, many sent two or three times, some for more money than there is

    @Test(invocationCount = 600, threadPoolSize = 24, dependsOnMethods = "transfersInOppositeDirectionsAllWentThrough")
    public void stormRandomTransfers() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int from = random.nextInt(PEOPLE.length);
        int to = (from + 1 + random.nextInt(PEOPLE.length - 1)) % PEOPLE.length;
        long amount = random.nextInt(10) == 0 ? 150_000 + random.nextInt(100_000) : 1 + random.nextInt(40_000);
        String key = "random-" + sent.incrementAndGet();
        int times = 1 + random.nextInt(3);
        String firstId = null;
        for (int i = 0; i < times; i++) {
            Client.Answer answer = client.transfer(key, PEOPLE[from], PEOPLE[to], amount);
            if (answer.status() != 201 && answer.status() != 409) {
                other.incrementAndGet();
            }
            if (firstId == null) {
                firstId = answer.text("id");
            }
            assertEquals(answer.text("id"), firstId, "every answer for one key names the same transfer");
            assertEquals(answer.replayed(), i > 0);
        }
    }

    @Test(dependsOnMethods = "stormRandomTransfers")
    public void afterTheStormTheBooksAgree() {
        Map<String, Object> audit = client.audit();
        assertEquals(other.get(), 0, "answers that were neither 201 nor 409");
        assertTrue((Boolean) audit.get("clean"), audit.toString());
        assertEquals(((Number) audit.get("moneyNow")).longValue(), 800_000);
        assertEquals(((Number) audit.get("keysPaidTwice")).longValue(), 0);
        assertEquals(((Number) audit.get("negativeBalances")).longValue(), 0);
        assertEquals(((Number) audit.get("balancesOff")).longValue(), 0);
        assertEquals(((Number) audit.get("lopsidedTransfers")).longValue(), 0);
        assertEquals(((Number) audit.get("posted")).longValue() + ((Number) audit.get("rejected")).longValue(), 901, "one transfer per key: 1 + 300 + 600");
        assertTrue(((Number) audit.get("rejected")).longValue() > 0, "some asked for more money than there was");
        assertTrue(((Number) audit.get("replays")).longValue() > 300, audit.toString());
    }
}
