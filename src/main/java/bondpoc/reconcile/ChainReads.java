package bondpoc.reconcile;

import bondpoc.chain.ChainClient;
import bondpoc.chain.ChainException;
import java.math.BigInteger;
import java.util.List;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;

/**
 * The few contract reads the reconciliation needs, as plain eth_calls through {@link ChainClient}. The factory and the
 * gateway are hand-written wrappers without these getters, and a raw call needs no wrapper at all.
 */
@Component
public class ChainReads {
    private final ChainClient chain;

    public ChainReads(ChainClient chain) {
        this.chain = chain;
    }

    /** An address getter without arguments, lowercase. */
    public String address(String contract, String function) {
        return ((Address) single(contract, new Function(function, List.of(), List.of(new TypeReference<Address>() {})))).getValue().toLowerCase();
    }

    public String text(String contract, String function) {
        return ((Utf8String) single(contract, new Function(function, List.of(), List.of(new TypeReference<Utf8String>() {})))).getValue();
    }

    public boolean bool(String contract, String function) {
        return ((Bool) single(contract, new Function(function, List.of(), List.of(new TypeReference<Bool>() {})))).getValue();
    }

    public boolean bool(String contract, String function, String addressArgument) {
        return ((Bool) single(contract, new Function(function, List.of(new Address(addressArgument)),
                List.of(new TypeReference<Bool>() {})))).getValue();
    }

    public BigInteger uint(String contract, String function, String addressArgument) {
        return ((Uint256) single(contract, new Function(function, List.of(new Address(addressArgument)),
                List.of(new TypeReference<Uint256>() {})))).getValue();
    }

    private Type<?> single(String contract, Function function) {
        String result = chain.call(contract, FunctionEncoder.encode(function));
        List<Type> decoded = FunctionReturnDecoder.decode(result, function.getOutputParameters());
        if (decoded.isEmpty()) {
            throw new ChainException(function.getName() + "() on " + contract + " returned no value (" + result + ")");
        }
        return decoded.get(0);
    }
}
