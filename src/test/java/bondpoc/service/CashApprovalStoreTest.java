package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;

import bondpoc.config.AppProperties;
import java.math.BigInteger;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CashApprovalStoreTest {
    private static final String INVESTOR = "0x70997970C51812dc3A010C7d01b50e0d17dc79C8";
    private static final String DEAL_A = "0x00000000000000000000000000000000000000A1";
    private static final String DEAL_B = "0x00000000000000000000000000000000000000B1";

    @TempDir Path dir;

    private CashApprovalStore store() {
        return new CashApprovalStore(new AppProperties(null, null, dir.resolve("deployment-state.json").toString(), null, null));
    }

    @Test
    void anApprovalForAnotherDealReplacesTheEarlierOneAndSurvivesARestart() {
        CashApprovalStore store = store();
        store.record(INVESTOR, DEAL_A, BigInteger.TEN);
        store.record(INVESTOR.toLowerCase(), DEAL_B, BigInteger.TWO); // the investor has one allowance slot on-chain

        var found = store().find(INVESTOR).orElseThrow(); // a new instance reads the file
        assertThat(found.bondToken()).isEqualTo(DEAL_B.toLowerCase());
        assertThat(found.amountRaw()).isEqualTo(BigInteger.TWO);
    }

    @Test
    void aConsumedApprovalIsGone() {
        CashApprovalStore store = store();
        store.record(INVESTOR, DEAL_A, BigInteger.TEN);

        store.consume(INVESTOR);

        assertThat(store.find(INVESTOR)).isEmpty();
        assertThat(store().find(INVESTOR)).isEmpty();
    }
}
