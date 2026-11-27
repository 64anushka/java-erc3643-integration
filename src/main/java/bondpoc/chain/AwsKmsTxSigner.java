package bondpoc.chain;

import java.math.BigInteger;
import java.util.Arrays;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Sequence;
import org.web3j.crypto.ECDSASignature;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.KmsClientBuilder;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.MessageType;
import software.amazon.awssdk.services.kms.model.SignRequest;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

/**
 * Signs with an asymmetric ECC_SECG_P256K1 key held in AWS KMS. The private key never leaves KMS:
 * this class only sends digests and receives DER signatures. Credentials come from the default
 * AWS SDK chain and need kms:GetPublicKey and kms:Sign on the key.
 */
public class AwsKmsTxSigner implements TxSigner {
    private final KmsClient kms;
    private final String keyId;
    private final String address;

    public AwsKmsTxSigner(String keyId, String region) {
        this.keyId = keyId;
        KmsClientBuilder builder = KmsClient.builder();
        if (region != null && !region.isBlank()) {
            builder.region(Region.of(region.trim()));
        }
        this.kms = builder.build();

        byte[] spki = kms.getPublicKey(GetPublicKeyRequest.builder().keyId(keyId).build()).publicKey().asByteArray();
        // The uncompressed EC point (0x04 || X || Y, 65 bytes) is the tail of the SubjectPublicKeyInfo.
        byte[] point = Arrays.copyOfRange(spki, spki.length - 65, spki.length);
        if (point[0] != 0x04) {
            throw new ChainException("Unexpected public key format from KMS - is the key ECC_SECG_P256K1?");
        }
        this.address = Keys.toChecksumAddress(Keys.getAddress(new BigInteger(1, Arrays.copyOfRange(point, 1, 65))));
    }

    @Override
    public String address() {
        return address;
    }

    @Override
    public Sign.SignatureData signDigest(byte[] digest) {
        byte[] der = kms.sign(SignRequest.builder()
                        .keyId(keyId)
                        .message(SdkBytes.fromByteArray(digest))
                        .messageType(MessageType.DIGEST)
                        .signingAlgorithm(SigningAlgorithmSpec.ECDSA_SHA_256)
                        .build())
                .signature()
                .asByteArray();

        ASN1Sequence seq = ASN1Sequence.getInstance(der);
        BigInteger r = ((ASN1Integer) seq.getObjectAt(0)).getValue();
        BigInteger s = ((ASN1Integer) seq.getObjectAt(1)).getValue();
        // Ethereum only accepts the low-S form
        ECDSASignature sig = new ECDSASignature(r, s).toCanonicalised();

        String expected = Numeric.cleanHexPrefix(address).toLowerCase();
        for (int recId = 0; recId < 2; recId++) {
            BigInteger recovered = Sign.recoverFromSignature(recId, sig, digest);
            if (recovered != null && Keys.getAddress(recovered).equalsIgnoreCase(expected)) {
                return new Sign.SignatureData(
                        (byte) (27 + recId),
                        Numeric.toBytesPadded(sig.r, 32),
                        Numeric.toBytesPadded(sig.s, 32));
            }
        }
        throw new ChainException("Could not determine the recovery id for the KMS signature");
    }
}
