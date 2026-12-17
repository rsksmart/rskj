package co.rsk.peg.lockingcap;

import static co.rsk.peg.lockingcap.LockingCapStorageIndexKey.LOCKING_CAP;
import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP134;

import co.rsk.bitcoinj.core.Coin;
import co.rsk.peg.BridgeSerializationUtils;
import co.rsk.peg.storage.StorageAccessor;
import java.util.Optional;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;

public class LockingCapStorageProviderImpl implements LockingCapStorageProvider {

    private Coin lockingCap;
    private final StorageAccessor bridgeStorageAccessor;

    public LockingCapStorageProviderImpl(StorageAccessor bridgeStorageAccessor) {
        this.bridgeStorageAccessor = bridgeStorageAccessor;
    }

    @Override
    public Optional<Coin> getLockingCap(ActivationConfig.ForBlock activations) {
        if (!activations.isActive(RSKIP134)) {
            return Optional.empty();
        }

        if (lockingCap == null) {
            initializeLockingCap();
        }
        return Optional.ofNullable(lockingCap);
    }

    private synchronized void initializeLockingCap() {
        lockingCap = bridgeStorageAccessor.getFromRepository(LOCKING_CAP.getKey(), BridgeSerializationUtils::deserializeCoin);
    }

    @Override
    public void setLockingCap(Coin lockingCap) {
        this.lockingCap = lockingCap;
    }

    @Override
    public void save(ActivationConfig.ForBlock activations) {
        if (!activations.isActive(RSKIP134)) {
            return;
        }

        if (lockingCap == null) {
            // Nothing read the locking cap and nothing set it during this
            // transaction, so there is nothing to save.
            //
            // The previous code called getLockingCap() here, which falls
            // through to initializeLockingCap() and reads the cell from the
            // repository whenever the field is uncached -- then wrote the
            // identical value straight back. Every Bridge transaction after
            // RSKIP134 therefore paid for a full trie descent to the cap cell
            // and a redundant write, including transactions that have nothing
            // to do with the cap, such as updateCollections().
            //
            // Every other storage provider on this bridge already guards its
            // save the same way; see FeePerKbStorageProviderImpl.saveFeePerKb.
            return;
        }

        bridgeStorageAccessor.saveToRepository(
            LOCKING_CAP.getKey(),
            lockingCap,
            BridgeSerializationUtils::serializeCoin
        );
    }
}
