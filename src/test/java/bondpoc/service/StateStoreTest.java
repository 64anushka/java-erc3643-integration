package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import bondpoc.api.ApiException;
import bondpoc.chain.ChainClient;
import bondpoc.config.AppProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deals are saved per chain: pointed at another chain, the backend sees none of them (and cannot remove them). */
class StateStoreTest {
    private static final long CHAIN = 31337;
    private static final long OTHER_CHAIN = 11155111;
    private static final String TOKEN_A = "0x00000000000000000000000000000000000000a1";
    private static final String TOKEN_B = "0x00000000000000000000000000000000000000b1";

    @TempDir Path dir;

    private StateStore store(long chainId) {
        return store(chainId, Set.of(TOKEN_A, TOKEN_B));
    }

    /** @param withCode the tokens that have contract code on this chain */
    private StateStore store(long chainId, Set<String> withCode) {
        ChainClient chain = mock(ChainClient.class);
        when(chain.chainId()).thenReturn(chainId);
        when(chain.hasCode(anyString())).thenAnswer(call -> withCode.contains(call.<String>getArgument(0).toLowerCase()));
        return new StateStore(new AppProperties(null, null, dir.resolve("deployment-state.json").toString(), null, null), chain);
    }

    @Test
    void aDealIsOnlySeenOnTheChainItWasSavedOn() {
        store(CHAIN).save(deal(TOKEN_A));
        store(OTHER_CHAIN).save(deal(TOKEN_B));

        assertThat(store(CHAIN).all()).extracting(DeploymentState::token).containsExactly(TOKEN_A);
        assertThat(store(OTHER_CHAIN).all()).extracting(DeploymentState::token).containsExactly(TOKEN_B);
        assertThatThrownBy(() -> store(OTHER_CHAIN).require(TOKEN_A))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("on chain " + OTHER_CHAIN);
    }

    @Test
    void removingOnOneChainLeavesTheOtherChainsDealsAlone() {
        store(CHAIN).save(deal(TOKEN_A));
        StateStore other = store(OTHER_CHAIN);

        other.remove(TOKEN_A); // e.g. the reconciliation's orphan policy "remove" while pointed at the wrong chain
        other.save(deal(TOKEN_B));

        assertThat(store(CHAIN).all()).extracting(DeploymentState::token).containsExactly(TOKEN_A);
    }

    @Test
    void theDealsOfAnOlderFileGoToTheChainWhereTheirTokenExists() throws Exception {
        writeOlderFile(List.of(deal(TOKEN_A), deal(TOKEN_B)));

        // TOKEN_B does not exist on this chain: it stays unassigned (and is not shown or removed here)
        assertThat(store(CHAIN, Set.of(TOKEN_A)).all()).extracting(DeploymentState::token).containsExactly(TOKEN_A);
        // ... and goes to the first chain where it exists
        assertThat(store(OTHER_CHAIN, Set.of(TOKEN_B)).all()).extracting(DeploymentState::token).containsExactly(TOKEN_B);
        assertThat(store(CHAIN, Set.of()).all()).extracting(DeploymentState::token).containsExactly(TOKEN_A);
        assertThat(Files.readString(dir.resolve("deployment-state.json"))).doesNotContain(StateStore.UNASSIGNED);
    }

    @Test
    void theSingleDealOfAnEvenOlderFileIsReadToo() throws Exception {
        writeOlderFile(deal(TOKEN_A));

        assertThat(store(CHAIN).require().token()).isEqualTo(TOKEN_A);
    }

    private void writeOlderFile(Object content) throws Exception {
        new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .writeValue(dir.resolve("deployment-state.json").toFile(), content);
    }

    private static DeploymentState deal(String token) {
        return new DeploymentState(null, null, null, null, null, null, null, null, token, null, null, "Bond", "BND", 5000,
                BigInteger.TEN, List.of(), List.of(), Instant.parse("2026-12-01T00:00:00Z"));
    }
}
