package bondpoc.chain;

import bondpoc.api.ApiException;
import bondpoc.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Hands out the admin signer (KMS or private key, created lazily): the Platform Admin / Registrar / B&D account.
 * Investors sign their own transactions in their wallets; the backend has no investor keys.
 */
@Component
public class SignerProvider {
    private final AppProperties props;
    private TxSigner admin;

    public SignerProvider(AppProperties props) {
        this.props = props;
    }

    /** Platform Admin + Registrar + B&D - one account. */
    public synchronized TxSigner admin() {
        if (admin == null) {
            AppProperties.Signer cfg = props.signer();
            if ("kms".equalsIgnoreCase(cfg.type())) {
                if (isBlank(cfg.kmsKeyId())) {
                    throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "KMS_KEY_ID is not configured");
                }
                admin = new AwsKmsTxSigner(cfg.kmsKeyId(), cfg.awsRegion());
            } else if ("private-key".equalsIgnoreCase(cfg.type())) {
                if (isBlank(cfg.adminPrivateKey())) {
                    throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                            "ADMIN_PRIVATE_KEY (or DEPLOYER_PRIVATE_KEY) is not configured");
                }
                admin = new PrivateKeyTxSigner(cfg.adminPrivateKey());
            } else {
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "app.signer.type must be 'kms' or 'private-key', got: " + cfg.type());
            }
        }
        return admin;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
