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
package co.rsk.core.bc;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.blockchain.utils.BlockMiner;
import co.rsk.remasc.RemascTransaction;
import co.rsk.validators.RemascValidationRule;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Block;
import org.ethereum.core.Blockchain;
import org.ethereum.core.ImportResult;
import org.ethereum.core.Rskip546TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.util.RskTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A typed envelope shaped like the Remasc transaction, in the last position of a block, is read as an
 * ordinary transaction. The block must then be rejected by the node's own validation chain when it is
 * imported, without any exception on the way. A block built the same way with the legacy Remasc
 * transaction is the control: it must import, so the rejection can only come from the last transaction.
 */
class RemascSlotBlockImportTest {

    @TempDir
    Path tempDir;

    private RskTestContext context;
    private Blockchain blockchain;
    private Block genesis;

    @BeforeEach
    void setUp() {
        context = new RskTestContext(tempDir, "--regtest");
        blockchain = context.getBlockchain();
        genesis = blockchain.getBestBlock();
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void blockEndingWithTheLegacyRemascTransaction_isImported() {
        Block block = receivedFromTheWire(minedChildOfGenesisEndingWith(null));

        assertInstanceOf(RemascTransaction.class, lastTransactionOf(block));
        assertTrue(context.getBlockValidationRule().isValid(block));
        assertEquals(ImportResult.IMPORTED_BEST, blockchain.tryToConnect(block));
        assertEquals(1L, blockchain.getBestBlock().getNumber());
    }

    @Test
    void blockEndingWithAnUnsignedType1RemascShapedEnvelope_isRejectedOnImport() {
        assertRejectedOnImport(Rskip546TestSupport.unsignedRemascShapedType1Bytes());
    }

    @Test
    void blockEndingWithAnUnsignedType2RemascShapedEnvelope_isRejectedOnImport() {
        assertRejectedOnImport(Rskip546TestSupport.unsignedRemascShapedType2Bytes());
    }

    private void assertRejectedOnImport(byte[] typedEnvelope) {
        Block block = receivedFromTheWire(minedChildOfGenesisEndingWith(Transaction.fromRaw(typedEnvelope)));

        Transaction last = lastTransactionOf(block);
        assertTrue(last.getTypePrefix().isTyped(), "The last transaction must reach the validator as a typed transaction");
        assertFalse(last instanceof RemascTransaction, "A typed envelope must never be read as the Remasc transaction");

        assertFalse(new RemascValidationRule().isValid(block));
        assertFalse(context.getBlockValidationRule().isValid(block));
        assertEquals(ImportResult.INVALID_BLOCK, blockchain.tryToConnect(block));
        assertEquals(genesis.getHash(), blockchain.getBestBlock().getHash());
    }

    /**
     * Builds and mines a child of genesis whose only transaction is the legacy Remasc transaction, or the
     * given replacement. Everything else in the block, including the executed state, comes from the
     * Remasc version, so a replacement changes nothing but the last transaction and the transactions root.
     */
    private Block minedChildOfGenesisEndingWith(Transaction replacementOfRemasc) {
        ActivationConfig activationConfig = context.getRskSystemProperties().getActivationConfig();
        BlockGenerator blockGenerator = new BlockGenerator(context.getRskSystemProperties().getNetworkConstants(), activationConfig);

        Block block = blockGenerator.createChildBlock(genesis, List.of(new RemascTransaction(1L)), genesis.getStateRoot());
        context.getBlockExecutor().executeAndFill(block, genesis.getHeader());

        if (replacementOfRemasc != null) {
            List<Transaction> transactions = List.of(replacementOfRemasc);
            block.setTransactionsList(transactions);
            boolean isRskip126Enabled = activationConfig.isActive(ConsensusRule.RSKIP126, block.getNumber());
            block.getHeader().setTransactionsRoot(BlockHashesHelper.getTxTrieRoot(transactions, isRskip126Enabled));
        }

        // Mine the block in the form a peer would send it, so the merged-mining hash matches the one the validator checks.
        return new BlockMiner(activationConfig).mineBlock(receivedFromTheWire(block));
    }

    private Block receivedFromTheWire(Block block) {
        return context.getBlockFactory().decodeBlock(block.getEncoded());
    }

    private static Transaction lastTransactionOf(Block block) {
        List<Transaction> transactions = block.getTransactionsList();
        return transactions.get(transactions.size() - 1);
    }
}
