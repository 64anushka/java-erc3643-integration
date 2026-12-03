package bondpoc.chain;

import bondpoc.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.RemoteCall;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.tx.Contract;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.exceptions.ContractCallException;
import org.web3j.tx.gas.ContractGasProvider;

/**
 * Access to the web3j contract wrappers in {@code bondpoc.chain.contracts} (generated at build time from the
 * bundled ABI artifacts, see pom.xml). Services use the wrappers directly:
 * <pre>
 *   Token token = contracts.load(Token::load, tokenAddress);
 *   steps.tx(contracts.send("mint", token.mint(to, amount)));
 *   boolean paused = contracts.call(token.paused());
 *   TxResult deployed = contracts.deploy("Token", Token::deploy);
 * </pre>
 * Every transaction is sent by the admin account through the {@code adminTransactionManager} bean. This class only
 * adds what every call needs: a {@link TxResult} for the step log, and errors that name the call.
 */
@Component
public class Contracts {
    private static final Logger log = LoggerFactory.getLogger(Contracts.class);

    public static final String ZERO_ADDRESS = "0x0000000000000000000000000000000000000000";

    /** A generated wrapper's {@code load(address, web3j, transactionManager, gasProvider)}. */
    @FunctionalInterface
    public interface Loader<T extends Contract> {
        T load(String address, Web3j web3j, TransactionManager transactionManager, ContractGasProvider gasProvider);
    }

    /** A generated wrapper's {@code deploy(web3j, transactionManager, gasProvider, constructor args...)}. */
    @FunctionalInterface
    public interface Deployer<T extends Contract> {
        RemoteCall<T> deploy(Web3j web3j, TransactionManager transactionManager, ContractGasProvider gasProvider);
    }

    private final Web3j web3j;
    private final TransactionManager adminTransactionManager;
    private final ContractGasProvider gasProvider;
    private final ChainClient chainClient;

    public Contracts(Web3j web3j, TransactionManager adminTransactionManager, ContractGasProvider gasProvider,
                     ChainClient chainClient) {
        this.web3j = web3j;
        this.adminTransactionManager = adminTransactionManager;
        this.gasProvider = gasProvider;
        this.chainClient = chainClient;
    }

    /** The wrapper for the contract at {@code address}; its transactions are sent by the admin. */
    public <T extends Contract> T load(Loader<T> loader, String address) {
        return loader.load(address, web3j, adminTransactionManager, gasProvider);
    }

    /** Deploys a contract, waits until the node serves its code and returns the transaction (with the address). */
    public <T extends Contract> TxResult deploy(String contractName, Deployer<T> deployer) {
        String label = "deploy " + contractName;
        Contract contract = run(label, deployer.deploy(web3j, adminTransactionManager, gasProvider));
        TransactionReceipt receipt = contract.getTransactionReceipt()
                .orElseThrow(() -> new ChainException(label + ": no deployment receipt"));
        chainClient.awaitCode(contract.getContractAddress());
        return mined(label, receipt);
    }

    /** Sends a transaction and waits until it is mined. */
    public TxResult send(String label, RemoteCall<TransactionReceipt> transaction) {
        return mined(label, receipt(label, transaction));
    }

    /** Like {@link #send}, but returns the receipt, e.g. to read events with the wrapper's {@code get...Events}. */
    public TransactionReceipt receipt(String label, RemoteCall<TransactionReceipt> transaction) {
        return run(label, transaction);
    }

    /** A read (eth_call). */
    public <T> T call(RemoteCall<T> read) {
        return run("eth_call", read);
    }

    public static TxResult mined(String label, TransactionReceipt receipt) {
        log.info("{} mined: {}", label, receipt.getTransactionHash());
        return TxResult.of(label, receipt);
    }

    /** Runs a wrapper call; failures become a {@link ChainException} that names the call. */
    private static <T> T run(String label, RemoteCall<T> call) {
        try {
            return call.send();
        } catch (ApiException e) {
            throw e; // e.g. the RPC URL is not configured
        } catch (TxOutcomeUnknownException e) {
            throw new TxOutcomeUnknownException(e.hash(), label + ": " + e.getMessage(), e); // keeps the type: sent, maybe mined
        } catch (ChainException e) {
            throw new ChainException(label + ": " + e.getMessage(), e);
        } catch (TransactionException e) {
            throw new ChainException(label + " reverted on-chain transaction: " + e.getMessage(), e);
        } catch (ContractCallException e) {
            throw new ChainException(label + " reverted contract-call: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ChainException(label + " failed: " + e.getMessage(), e);
        }
    }
}
