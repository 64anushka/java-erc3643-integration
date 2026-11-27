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
        /** Price of one bond in EURd base units (6 decimals). */
        BigInteger pricePerBondRaw,
        /** Wallets registered in the identity registry (admin first). */
        List<String> whitelisted,
        /** Wallets that were funded with EURd cash at deployment. */
        List<String> funded,
        Instant deployedAt) {}
