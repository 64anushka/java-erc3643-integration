package bondpoc.service;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;

/** Everything later API calls (mint, settlement) need to know about the latest deployment. */
public record DeploymentState(
        String adminRegistrarBnd,
        String implementationAuthority,
        String idFactory,
        String factory,
        String gateway,
        String supplyLimitModule,
        String cashToken,
        String dvd,
        String token,
        String identityRegistry,
        String compliance,
        String tokenName,
        String tokenSymbol,
        long supplyLimit,
        /** Price of one bond in raw units of the cash token (its decimals() apply). */
        BigInteger pricePerBondRaw,
        /** Wallets registered in the identity registry (admin first). */
        List<String> whitelisted,
        /** Wallets that were funded with the cash token at deployment. */
        List<String> funded,
        Instant deployedAt) {

    /** The same deal with another price per bond (raw cash-token units). */
    public DeploymentState withPrice(BigInteger price) {
        return new DeploymentState(adminRegistrarBnd, implementationAuthority, idFactory, factory, gateway, supplyLimitModule,
                cashToken, dvd, token, identityRegistry, compliance, tokenName, tokenSymbol, supplyLimit, price, whitelisted,
                funded, deployedAt);
    }

    /** The same deal with the on-chain fields replaced by what the chain says (the off-chain ones, e.g. the price, stay). */
    public DeploymentState withChainFields(String newIdentityRegistry, String newCompliance, String newName, String newSymbol) {
        return new DeploymentState(adminRegistrarBnd, implementationAuthority, idFactory, factory, gateway, supplyLimitModule,
                cashToken, dvd, token, newIdentityRegistry, newCompliance, newName, newSymbol, supplyLimit, pricePerBondRaw,
                whitelisted, funded, deployedAt);
    }
}
