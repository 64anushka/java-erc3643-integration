package bondpoc.service;

import bondpoc.chain.ContractClient;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxSigner;
import bondpoc.dto.MintRequest;
import bondpoc.dto.OperationResult;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Step 9 (plus the DVD allowance of step 10): B&D mints bonds to itself, unpauses the token and approves the DVD manager. */
@Service
public class BondService {
    private final ContractClient contractClient;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;

    public BondService(ContractClient contractClient, SignerProvider signerProvider, StateStore stateStore) {
        this.contractClient = contractClient;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
    }

    public OperationResult mintToBnd(MintRequest mintRequest) {
        DeploymentState deploymentState = stateStore.require(mintRequest != null ? mintRequest.tokenAddress() : null);
        TxSigner bndSigner = signerProvider.admin();
        String bndAddress = bndSigner.address();
        String bondTokenAddress = deploymentState.token();
        long mintAmount = mintRequest != null && mintRequest.amount() != null ? mintRequest.amount() : deploymentState.supplyLimit();

        StepRecorder stepRecorder = new StepRecorder();

        stepRecorder.run("Step 9a: mint " + mintAmount + " bonds to B&D", () ->
                stepRecorder.tx(contractClient.mint(bndSigner, bondTokenAddress, bndAddress, BigInteger.valueOf(mintAmount))));

        stepRecorder.run("Step 9b: unpause token", () -> {
            if (contractClient.isPaused(bondTokenAddress)) {
                stepRecorder.tx(contractClient.unpause(bndSigner, bondTokenAddress));
            }
        });

        // The DVD manager pulls the bonds from B&D when an investor takes a trade, so it needs an allowance.
        BigInteger bndBondBalance = contractClient.balanceOf(bondTokenAddress, bndAddress);
        stepRecorder.run("Step 10b: approve DVD manager to move B&D bonds", () ->
                stepRecorder.tx(contractClient.approve(bndSigner, bondTokenAddress, deploymentState.dvd(), bndBondBalance)));

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("token", bondTokenAddress);
        details.put("bndWallet", bndAddress);
        details.put("minted", mintAmount);
        details.put("bndBondBalance", bndBondBalance);
        details.put("dvdAllowance", bndBondBalance);
        return new OperationResult("Minted " + mintAmount + " bonds to B&D wallet " + bndAddress, details, stepRecorder.steps);
    }
}
