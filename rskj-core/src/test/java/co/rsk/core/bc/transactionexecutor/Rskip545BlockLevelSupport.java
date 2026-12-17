/*
 * This file is part of RskJ
 * Copyright (C) 2026 RSK Labs Ltd.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package co.rsk.core.bc.transactionexecutor;

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import org.bouncycastle.util.BigIntegers;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Block;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;

import java.math.BigInteger;
import java.util.List;

import static co.rsk.RskTestUtils.createRepository;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs one set-code transaction in a real regtest block, with RSKIP-545 active, against a real
 * repository. The block's minimum gas price is 1 and every transaction pays a gas price of 1, so
 * fees in wei equal gas.
 */
final class Rskip545BlockLevelSupport {

    static final BigInteger CHAIN_ID = BigInteger.valueOf(33);
    static final Coin SENDER_FUNDS = Coin.valueOf(10_000_000);
    /** A gas limit above every vector's gas use, so it never decides the outcome. */
    static final long AMPLE_GAS_LIMIT = 100_000;

    /** The spec's delegate address and its delegation indicator. */
    static final RskAddress DELEGATE = Rskip545TestSupport.SPEC_DELEGATE;
    static final byte[] INDICATOR_TO_DELEGATE = Rskip545TestSupport.INDICATOR_TO_SPEC_DELEGATE;
    /** A second delegate, for re-delegation and for a delegation that is already in place. */
    static final RskAddress OTHER_DELEGATE = new RskAddress("00000000000000000000000000000000000000aa");
    static final byte[] INDICATOR_TO_OTHER_DELEGATE = Hex.decode("ef010000000000000000000000000000000000000000aa");

    private final TestSystemProperties config = DelegatedEoaTestSupport.rskip545Active();
    private final Repository track = createRepository().startTracking();

    Rskip545BlockLevelSupport() {
        assertTrue(CHAIN_ID.equals(BigInteger.valueOf(config.getNetworkConstants().getChainId())), "regtest chain ID is 33");
    }

    static ECKey key(String seed) {
        return ECKey.fromPrivate(HashUtil.keccak256(seed.getBytes()));
    }

    static RskAddress address(ECKey key) {
        return new RskAddress(key.getAddress());
    }

    /**
     * Signs {@code keccak256(0x05 || rlp([chain_id, address, nonce]))}, built here from the spec
     * formula rather than with the production signing hash.
     */
    static SetCodeAuthorization authorization(ECKey authority, BigInteger chainId, RskAddress delegate, BigInteger nonce) {
        ECDSASignature signature = ECDSASignature.fromSignature(authority.sign(HashUtil.keccak256(
                ByteUtil.merge(new byte[]{0x05}, RLP.encodeList(
                        RLP.encodeBigInteger(chainId),
                        RLP.encodeElement(delegate.getBytes()),
                        RLP.encodeBigInteger(nonce))))));
        return new SetCodeAuthorization(chainId, delegate, BigIntegers.asUnsignedByteArray(nonce), signature);
    }

    static SetCodeAuthorization authorization(ECKey authority, RskAddress delegate, BigInteger nonce) {
        return authorization(authority, CHAIN_ID, delegate, nonce);
    }

    /** The same tuple with its signature replaced. */
    static SetCodeAuthorization withSignature(SetCodeAuthorization tuple, BigInteger r, BigInteger s, int v) {
        return new SetCodeAuthorization(tuple.getChainId(), tuple.getAddress(), tuple.getNonceBytes(),
                ECDSASignature.fromComponents(BigIntegers.asUnsignedByteArray(r), BigIntegers.asUnsignedByteArray(s), (byte) v));
    }

    static Transaction setCodeTransaction(ECKey sender, BigInteger nonce, long gasLimit, RskAddress destination,
                                          SetCodeAuthorization... authorizations) {
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(CHAIN_ID.byteValueExact())
                .nonce(nonce)
                .gasLimit(BigInteger.valueOf(gasLimit))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(destination)
                .value(Coin.ZERO)
                .data(ByteUtil.EMPTY_BYTE_ARRAY)
                .authorizationList(List.of(authorizations))
                .build();
        tx.sign(sender.getPrivKeyBytes());
        return tx;
    }

    void fund(RskAddress account, Coin balance) {
        track.createAccount(account);
        track.addBalance(account, balance);
    }

    void saveContract(RskAddress account, byte[] code) {
        Rskip545TestSupport.saveContract(track, account, code);
    }

    /** Writes a delegation directly into state, as a previous set-code transaction would have. */
    void saveDelegation(RskAddress authority, byte[] indicator) {
        Rskip545TestSupport.saveDelegation(track, authority, indicator);
    }

    long intrinsicGas(Transaction tx) {
        return tx.transactionCost(config.getNetworkConstants(), config.getActivationConfig().forBlock(1),
                new BlockTxSignatureCache(new ReceivedTxSignatureCache()));
    }

    /**
     * Whether a transaction was valid, as {@link TransactionExecutor#executeTransaction()} reported,
     * and the executor that ran it.
     */
    record Outcome(boolean valid, TransactionExecutor executor) {
    }

    /** Executes the transaction as the first one of block 1, whatever the outcome. */
    Outcome execute(Transaction tx) {
        track.commit();
        Block block = DelegatedEoaTestSupport.createBlock(config, track, tx, BigInteger.ONE);
        assertTrue(config.getActivationConfig().isActive(ConsensusRule.RSKIP545, block.getNumber()));

        TransactionExecutor executor = DelegatedEoaTestSupport.executorFactory(config).newInstance(tx, 0, block.getCoinbase(), track, block, 0L);
        boolean valid = executor.executeTransaction();
        return new Outcome(valid, executor);
    }

    static long gasUsed(Outcome outcome) {
        return new BigInteger(1, outcome.executor().getReceipt().getGasUsed()).longValueExact();
    }

    BigInteger nonceOf(RskAddress account) {
        return track.getNonce(account);
    }

    void setNonce(RskAddress account, BigInteger nonce) {
        track.setNonce(account, nonce);
    }

    Coin balanceOf(RskAddress account) {
        return track.getBalance(account);
    }

    /** The code of the account, or an empty array when it has none. */
    byte[] codeOf(RskAddress account) {
        byte[] code = track.getCode(account);
        return code == null ? new byte[0] : code;
    }
}
