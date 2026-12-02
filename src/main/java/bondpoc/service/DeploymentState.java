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
        Instant deployedAt) {}
