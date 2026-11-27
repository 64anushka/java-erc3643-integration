package bondpoc.chain;

import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;

public class PrivateKeyTxSigner implements TxSigner {
    private final Credentials credentials;

    public PrivateKeyTxSigner(String privateKey) {
        this.credentials = Credentials.create(privateKey.trim());
    }

    @Override
    public String address() {
        return Keys.toChecksumAddress(credentials.getAddress());
    }

    @Override
    public Sign.SignatureData signDigest(byte[] digest) {
        // needToHash = false: the digest is already the keccak hash of the transaction
        return Sign.signMessage(digest, credentials.getEcKeyPair(), false);
    }
}
