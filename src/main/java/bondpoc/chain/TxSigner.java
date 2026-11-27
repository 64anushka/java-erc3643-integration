package bondpoc.chain;

import org.web3j.crypto.Sign;

/** Something that can sign a 32-byte keccak digest with a secp256k1 key and knows its own address. */
public interface TxSigner {
    /** EIP-55 checksummed address. */
    String address();

    /** Returns a low-S signature with v = 27 + recovery id (the format web3j's TransactionEncoder expects). */
    Sign.SignatureData signDigest(byte[] digest);
}
