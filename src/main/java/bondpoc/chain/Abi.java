package bondpoc.chain;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.DynamicStruct;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint16;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Hash;
import org.web3j.utils.Numeric;

/**
 * Minimal ABI helpers. The function selector is computed from a hand-written signature string (so tuple
 * parameters need no reflection magic) and the arguments are encoded with web3j's type encoder.
 */
public final class Abi {
    private Abi() {}

    /** Calldata: 4-byte selector of {@code signature} followed by the ABI-encoded {@code args}. */
    public static String call(String signature, Type... args) {
        String selector = Numeric.toHexString(Hash.sha3(signature.getBytes(StandardCharsets.UTF_8))).substring(0, 10);
        return selector + FunctionEncoder.encodeConstructor(Arrays.asList(args));
    }

    /** Contract creation data: bytecode followed by the ABI-encoded constructor arguments. */
    public static String creation(String bytecode, Type... ctorArgs) {
        return bytecode + FunctionEncoder.encodeConstructor(Arrays.asList(ctorArgs));
    }

    /** topic0 of an event, e.g. "Transfer(address,address,uint256)". */
    public static String eventTopic(String signature) {
        return Numeric.toHexString(Hash.sha3(signature.getBytes(StandardCharsets.UTF_8)));
    }

    // ---- value types ----

    public static Address addr(String a) {
        return new Address(a);
    }

    public static Uint256 u256(BigInteger v) {
        return new Uint256(v);
    }

    public static Uint256 u256(long v) {
        return new Uint256(BigInteger.valueOf(v));
    }

    public static Uint8 u8(int v) {
        return new Uint8(BigInteger.valueOf(v));
    }

    public static Bool bool(boolean v) {
        return new Bool(v);
    }

    public static Utf8String str(String s) {
        return new Utf8String(s);
    }

    public static DynamicBytes bytes(String hex) {
        return new DynamicBytes(Numeric.hexStringToByteArray(hex));
    }

    public static DynamicArray<Address> addressArray(List<String> addresses) {
        List<Address> list = new ArrayList<>();
        addresses.forEach(a -> list.add(new Address(a)));
        return new DynamicArray<>(Address.class, list);
    }

    public static DynamicArray<Uint16> uint16Array(int count, int value) {
        List<Uint16> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new Uint16(BigInteger.valueOf(value)));
        }
        return new DynamicArray<>(Uint16.class, list);
    }

    public static DynamicArray<DynamicBytes> bytesArray(List<String> hexValues) {
        List<DynamicBytes> list = new ArrayList<>();
        hexValues.forEach(h -> list.add(bytes(h)));
        return new DynamicArray<>(DynamicBytes.class, list);
    }

    // ---- structs used by the T-REX contracts ----

    /** ITREXImplementationAuthority.Version { uint8 major, minor, patch } */
    public static StaticStruct version(int major, int minor, int patch) {
        return new StaticStruct(u8(major), u8(minor), u8(patch));
    }

    /** ITREXImplementationAuthority.TREXContracts: six implementation addresses, in this order. */
    public static StaticStruct trexContracts(
            String token, String ctr, String ir, String irs, String tir, String mc) {
        return new StaticStruct(addr(token), addr(ctr), addr(ir), addr(irs), addr(tir), addr(mc));
    }

    /** ITREXFactory.TokenDetails */
    public static DynamicStruct tokenDetails(
            String owner,
            String name,
            String symbol,
            int decimals,
            String irs,
            String onchainId,
            List<String> irAgents,
            List<String> tokenAgents,
            List<String> complianceModules,
            List<String> complianceSettingsHex) {
        return new DynamicStruct(
                addr(owner),
                str(name),
                str(symbol),
                u8(decimals),
                addr(irs),
                addr(onchainId),
                addressArray(irAgents),
                addressArray(tokenAgents),
                addressArray(complianceModules),
                bytesArray(complianceSettingsHex));
    }

    /** ITREXFactory.ClaimDetails with no claim topics / issuers (a plain wallet whitelist needs none). */
    public static DynamicStruct emptyClaimDetails() {
        return new DynamicStruct(
                new DynamicArray<>(Uint256.class, Collections.<Uint256>emptyList()),
                new DynamicArray<>(Address.class, Collections.<Address>emptyList()),
                new DynamicArray<>(DynamicArray.class, Collections.<DynamicArray>emptyList()));
    }

    // ---- result decoding ----

    public static BigInteger toUint(String hex) {
        return hex == null || hex.equals("0x") ? BigInteger.ZERO : Numeric.toBigInt(hex);
    }

    public static boolean toBool(String hex) {
        return toUint(hex).signum() != 0;
    }

    public static String toAddress(String hex) {
        String clean = Numeric.cleanHexPrefix(hex);
        return org.web3j.crypto.Keys.toChecksumAddress("0x" + clean.substring(clean.length() - 40));
    }
}
