package bondpoc.service;

import bondpoc.chain.Contracts;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.MintRequest;
import bondpoc.dto.OperationResult;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Step 9 (plus the DVD allowance of step 10): B&D mints bonds to itself, unpauses the token and approves the DVD manager. */
@Service
public class BondService {
    private final Contracts contracts;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;

    public BondService(Contracts contracts, SignerProvider signerProvider, StateStore stateStore) {
        this.contracts = contracts;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
    }

    public OperationResult mintToBnd(MintRequest mintRequest) {
        DeploymentState deploymentState = stateStore.require(mintRequest != null ? mintRequest.tokenAddress() : null);
        String bndAddress = signerProvider.admin().address();
        String bondTokenAddress = deploymentState.token();
        long mintAmount = mintRequest != null && mintRequest.amount() != null ? mintRequest.amount() : deploymentState.supplyLimit();
        Token bondToken = contracts.load(Token::load, bondTokenAddress);

        StepRecorder stepRecorder = new StepRecorder();

        stepRecorder.run("Step 9a: mint " + mintAmount + " bonds to B&D", () ->
                stepRecorder.tx(contracts.send("mint(" + bndAddress + ")", bondToken.mint(bndAddress, BigInteger.valueOf(mintAmount)))));

        stepRecorder.run("Step 9b: unpause token", () -> {
            if (contracts.call(bondToken.paused())) {
                stepRecorder.tx(contracts.send("token.unpause", bondToken.unpause()));
            }
        });

        // The DVD manager pulls the bonds from B&D when an investor takes a trade, so it needs an allowance.
        BigInteger bndBondBalance = contracts.call(bondToken.balanceOf(bndAddress));
        stepRecorder.run("Step 10b: approve DVD manager to move B&D bonds", () ->
                stepRecorder.tx(contracts.send("approve(" + deploymentState.dvd() + ")",
                        bondToken.approve(deploymentState.dvd(), bndBondBalance))));

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("token", bondTokenAddress);
        details.put("bndWallet", bndAddress);
        details.put("minted", mintAmount);
        details.put("bndBondBalance", bndBondBalance);
        details.put("dvdAllowance", bndBondBalance);
        return new OperationResult("Minted " + mintAmount + " bonds to B&D wallet " + bndAddress, details, stepRecorder.steps);
    }
}
