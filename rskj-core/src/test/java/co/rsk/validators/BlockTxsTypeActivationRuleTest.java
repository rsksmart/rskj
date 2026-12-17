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
package co.rsk.validators;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.core.Coin;
import co.rsk.remasc.RemascTransaction;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.config.blockchain.upgrades.NetworkUpgrade;
import org.ethereum.core.Block;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The activation cases follow {@code PreActivationTypedTxImportTest}, where block execution rejects the same
 * blocks. {@link #isValid_type1Or2TxBeforeRskip545_shouldAccept} adds the per-type gate: only type 4 needs
 * RSKIP-545.
 */
class BlockTxsTypeActivationRuleTest {

    // Height of the block under test: a rule that activates at ACTIVE is active for it, one at INACTIVE is not
    private static final long BLOCK_HEIGHT = 1L;
    private static final long ACTIVE = BLOCK_HEIGHT;
    private static final long INACTIVE = BLOCK_HEIGHT + 1;

    private static final ECKey SENDER_KEY = ECKey.fromPrivate(BigInteger.valueOf(1_000_001L));
    private static final ECKey AUTHORITY_KEY = ECKey.fromPrivate(BigInteger.valueOf(1_000_002L));

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void isValid_typedTxBeforeRskip543_shouldReject(TransactionType type) {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(INACTIVE, INACTIVE, INACTIVE);
        Block block = blockWith(typedTx(type));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertFalse(isValid);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void isValid_typedTxBeforeRskip546_shouldReject(TransactionType type) {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(ACTIVE, ACTIVE, INACTIVE);
        Block block = blockWith(typedTx(type));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertFalse(isValid);
    }

    @Test
    void isValid_type4TxBeforeRskip545_shouldReject() {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(ACTIVE, INACTIVE, ACTIVE);
        Block block = blockWith(typedTx(TransactionType.TYPE_4));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertFalse(isValid);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2"})
    void isValid_type1Or2TxBeforeRskip545_shouldAccept(TransactionType type) {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(ACTIVE, INACTIVE, ACTIVE);
        Block block = blockWith(typedTx(type));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertTrue(isValid);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void isValid_typedTxAtActivation_shouldAccept(TransactionType type) {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(ACTIVE, ACTIVE, ACTIVE);
        Block block = blockWith(typedTx(type));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertTrue(isValid);
    }

    @Test
    void isValid_legacyTxBeforeActivation_shouldAccept() {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(INACTIVE, INACTIVE, INACTIVE);
        Block block = blockWith(legacyTx());

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertTrue(isValid);
    }

    @Test
    void isValid_typedTxAfterLegacyTxBeforeActivation_shouldReject() {
        // Arrange
        BlockTxsTypeActivationRule rule = ruleWithActivations(INACTIVE, INACTIVE, INACTIVE);
        Block block = blockWith(legacyTx(), typedTx(TransactionType.TYPE_1));

        // Act
        boolean isValid = rule.isValid(block);

        // Assert
        assertFalse(isValid);
    }

    private static BlockTxsTypeActivationRule ruleWithActivations(long rskip543Height, long rskip545Height, long rskip546Height) {
        Map<ConsensusRule, Long> activationHeights = EnumSet.allOf(ConsensusRule.class).stream()
                .collect(Collectors.toMap(Function.identity(), ignored -> 0L));
        activationHeights.put(ConsensusRule.RSKIP543, rskip543Height);
        activationHeights.put(ConsensusRule.RSKIP545, rskip545Height);
        activationHeights.put(ConsensusRule.RSKIP546, rskip546Height);

        return new BlockTxsTypeActivationRule(new ActivationConfig(activationHeights, new EnumMap<>(NetworkUpgrade.class)));
    }

    /**
     * Builds block 1 with the given transactions, followed by the Remasc transaction, as every block ends.
     */
    private static Block blockWith(Transaction... txs) {
        BlockGenerator blockGenerator = new BlockGenerator();
        Block genesis = blockGenerator.getGenesisBlock();
        List<Transaction> blockTxs = new ArrayList<>(List.of(txs));
        blockTxs.add(new RemascTransaction(BLOCK_HEIGHT));

        Block block = blockGenerator.createChildBlock(genesis, blockTxs, genesis.getStateRoot());

        assertEquals(BLOCK_HEIGHT, block.getNumber());
        return block;
    }

    private static Transaction legacyTx() {
        Transaction tx = Transaction.builder()
                .chainId(Rskip545TestSupport.REGTEST_CHAIN_ID)
                .nonce(BigInteger.ZERO)
                .gasPrice(Coin.valueOf(10))
                .gasLimit(BigInteger.valueOf(21_000))
                .receiveAddress(Rskip545TestSupport.DEFAULT_RECEIVER)
                .value(Coin.ZERO)
                .build();
        tx.sign(SENDER_KEY.getPrivKeyBytes());
        return tx;
    }

    private static Transaction typedTx(TransactionType type) {
        return Rskip545TestSupport.signedTypedTransaction(type, SENDER_KEY, AUTHORITY_KEY);
    }
}
