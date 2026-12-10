package kata.ledger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;

import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.testng.AbstractTestNGSpringContextTests;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** The audit must be able to fail. In naive mode the same request twice moves the money twice, and the audit says so. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "ledger.mode=naive")
public class NaiveModeTest extends AbstractTestNGSpringContextTests {
    @Value("${local.server.port}")
    private int port;
    @Autowired
    private Ledger ledger;

    @BeforeClass
    public void fresh() {
        ledger.reset();
    }

    @AfterClass(alwaysRun = true)
    public void tidy() {
        ledger.reset();
    }

    @Test
    public void withoutTheKeyTheSameRequestTwiceMovesTheMoneyTwiceAndTheAuditFindsIt() {
        Client client = new Client(port);
        Client.Answer first = client.transfer("naive-same-key", "ana", "beto", 2500);
        Client.Answer second = client.transfer("naive-same-key", "ana", "beto", 2500);
        assertEquals(first.status(), 201);
        assertEquals(second.status(), 201);
        assertFalse(second.replayed());
        Map<String, Object> audit = client.audit();
        assertEquals(((Number) audit.get("keysPaidTwice")).longValue(), 1);
        assertEquals(((Number) audit.get("movedTwice")).longValue(), 2500);
        assertEquals(audit.get("clean"), false);
        assertEquals(ledger.accounts().get(0).balance(), 95_000);
    }
}
