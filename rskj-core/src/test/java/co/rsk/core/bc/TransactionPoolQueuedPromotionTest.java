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
import co.rsk.core.Coin;
import co.rsk.core.genesis.TestGenesisLoader;
import co.rsk.crypto.Keccak256;
import co.rsk.remasc.RemascTransaction;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.TransactionBuilder;
import co.rsk.validators.BlockValidator;
import co.rsk.validators.DummyBlockValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.Blockchain;
import org.ethereum.core.ImportResult;
import org.ethereum.core.Transaction;
import org.ethereum.core.genesis.GenesisLoader;
import org.ethereum.listener.EthereumListener;
import org.ethereum.util.RskTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Exercises {@link TransactionPoolImpl#processBest(Block)} on a real chain: blocks are executed
 * and connected, so the nonce seen by the pool moves because a block was executed, not because
 * the pool saw the transaction that consumed it.
 */
class TransactionPoolQueuedPromotionTest {
    private static final String BALANCE_IN_WEI = "1000000000000000000";

    // hash of sender's nonce 1 transaction built by tx(sender, 1, 1000)
    private static final Keccak256 SENDER_NONCE_1_HASH =
            new Keccak256("c36f652a8d0600a94cbb6862392c2b94fd4f3665ffdbeb7f244e7f22b69a9f54");
    // hash of sender's nonce 2 transaction built by tx(sender, 2, 1000)
    private static final Keccak256 SENDER_NONCE_2_HASH =
            new Keccak256("9dc55671d309dfe6a9b06deb7df7053aa610967df429c65df13deead85232c0a");
    // transaction.outdated.threshold in reference.conf
    private static final int OUTDATED_THRESHOLD_IN_BLOCKS = 10;

    @TempDir
    public Path tempDir;

    private final Account sender = new AccountBuilder().name("queuedPromotionSender").build();
    private final Account otherSender = new AccountBuilder().name("queuedPromotionOtherSender").build();
    private final Account receiver = new AccountBuilder().name("queuedPromotionReceiver").build();
    private final Transaction senderNonce1 = tx(sender, 1, 1000);
    private final Transaction senderNonce2 = tx(sender, 2, 1000);
    private final BlockGenerator blockGenerator = new BlockGenerator();

    private RskTestContext context;
    private Blockchain blockchain;
    private TransactionPoolImpl pool;
    private Block genesis;

    @BeforeEach
    void setUp() {
        context = new RskTestContext(tempDir, "--regtest") {
            @Override
            protected GenesisLoader buildGenesisLoader() {
                return new TestGenesisLoader(getTrieStore(), genesisJson(), BigInteger.ZERO, true, true, true);
            }

            @Override
            protected BlockValidator buildBlockValidator() {
                // header and proof of work rules are out of scope; blocks are still executed and their state root checked
                return new DummyBlockValidator();
            }
        };
        blockchain = context.getBlockchain();
        pool = (TransactionPoolImpl) context.getTransactionPool();
        genesis = blockchain.getBestBlock();
        // not calling start() to avoid creating cleaner threads
        pool.processBest(genesis);

        Assertions.assertEquals(SENDER_NONCE_1_HASH, senderNonce1.getHash());
        Assertions.assertEquals(SENDER_NONCE_2_HASH, senderNonce2.getHash());
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void queuedTransactionAtStateNonceBecomesPendingAfterBlockFromOutsideThePool() {
        Transaction control = tx(otherSender, 0, 1000);
        addQueued(senderNonce1);
        Assertions.assertTrue(pool.addTransaction(control).pendingTransactionsWereAdded());

        Block block = mineSenderNonce0OutsideThePool(genesis, 2000);

        Set<Keccak256> expected = Set.of(SENDER_NONCE_1_HASH, control.getHash());
        Assertions.assertAll(
                () -> assertPool("after nonce 0 is mined", expected, Set.of()),
                () -> Assertions.assertEquals(expected, nextBlockTemplateHashes(block), "next block template"));
    }

    @Test
    void queuedSuccessorsArePromotedWithTheTransactionAtStateNonce() {
        addQueued(senderNonce2);
        addQueued(senderNonce1);

        mineSenderNonce0OutsideThePool(genesis, 2000);

        assertPool("after nonce 0 is mined", Set.of(SENDER_NONCE_1_HASH, SENDER_NONCE_2_HASH), Set.of());
    }

    @Test
    void queuedTransactionsOfEachSenderArePromotedAtTheirOwnStateNonce() {
        Transaction otherSenderNonce2 = tx(otherSender, 2, 1000);
        addQueued(senderNonce1);
        addQueued(otherSenderNonce2);

        Block block = connect(genesis, tx(sender, 0, 2000), tx(otherSender, 0, 2000), tx(otherSender, 1, 2000));
        Assertions.assertEquals(BigInteger.ONE, stateNonce(block, sender));
        Assertions.assertEquals(BigInteger.TWO, stateNonce(block, otherSender));

        assertPool("after the block", Set.of(SENDER_NONCE_1_HASH, otherSenderNonce2.getHash()), Set.of());
    }

    @Test
    void queuedTransactionIsPromotedWhenAReorgBringsItsPredecessor() {
        addQueued(senderNonce1);
        connect(connect(genesis));

        // a competing branch consumes the sender's nonce 0 in its first block and wins with its third
        Block side1 = connectSide(genesis, tx(sender, 0, 2000));
        Block side2 = connectSide(side1);
        assertPool("before the reorg", Set.of(), Set.of(SENDER_NONCE_1_HASH));

        Block newBest = connect(side2);
        Assertions.assertEquals(BigInteger.ONE, stateNonce(newBest, sender));

        assertPool("after the reorg", Set.of(SENDER_NONCE_1_HASH), Set.of());
    }

    @Test
    void promotedTransactionsAreAnnouncedAsPending() {
        addQueued(senderNonce2);
        addQueued(senderNonce1);
        EthereumListener listener = Mockito.mock(EthereumListener.class);
        context.getCompositeEthereumListener().addListener(listener);

        mineSenderNonce0OutsideThePool(genesis, 2000);

        // events are delivered on another thread
        Mockito.verify(listener, Mockito.timeout(5000))
                .onPendingTransactionsReceived(List.of(senderNonce1, senderNonce2));
    }

    @Test
    void queuedTransactionAtStateNonceThatCannotPayIsDroppedAndItsSuccessorStaysQueued() {
        addQueued(senderNonce2);
        addQueued(senderNonce1);

        // leaves 1000 wei, less than the 21000 wei of gas the nonce 1 transaction needs
        Block block = mineSenderNonce0OutsideThePool(genesis, 999_999_999_999_978_000L);
        Assertions.assertEquals(Coin.valueOf(1000), balance(block, sender));

        assertPool("after nonce 0 is mined", Set.of(), Set.of(SENDER_NONCE_2_HASH));
    }

    @Test
    void gappedQueuedTransactionStaysQueuedAndAgesOut() {
        addQueued(senderNonce2);

        // the sender's state nonce stays 0, so the gap never closes
        Block best = connectEmptyBlocksUpToOutdatedThreshold(Set.of(SENDER_NONCE_2_HASH));

        // one block past the threshold the age cleaner drops it, which it would not if each block re-admitted it
        connect(best);
        assertPool("past the threshold", Set.of(), Set.of());
    }

    @Test
    void queuedTransactionsThatExpireAtTheBlockReachingTheirNonceAreNotPromoted() {
        addQueued(senderNonce2);
        addQueued(senderNonce1);
        Block best = connectEmptyBlocksUpToOutdatedThreshold(Set.of(SENDER_NONCE_1_HASH, SENDER_NONCE_2_HASH));

        // the block that makes nonce 1 executable is also the one past the threshold
        mineSenderNonce0OutsideThePool(best, 2000);

        assertPool("past the threshold", Set.of(), Set.of());
    }

    private void addQueued(Transaction tx) {
        Assertions.assertTrue(pool.addTransaction(tx).queuedTransactionsWereAdded());
    }

    /**
     * Connects a block in which a transaction the pool never held consumes the sender's nonce 0.
     */
    private Block mineSenderNonce0OutsideThePool(Block parent, long valueInWei) {
        Block block = connect(parent, tx(sender, 0, valueInWei));
        Assertions.assertEquals(BigInteger.ONE, stateNonce(block, sender));
        return block;
    }

    private Block connectEmptyBlocksUpToOutdatedThreshold(Set<Keccak256> expectedQueued) {
        Assertions.assertEquals(OUTDATED_THRESHOLD_IN_BLOCKS, context.getRskSystemProperties().txOutdatedThreshold());
        Block best = genesis;
        for (int i = 0; i < OUTDATED_THRESHOLD_IN_BLOCKS; i++) {
            best = connect(best);
            assertPool("at block " + best.getNumber(), Set.of(), expectedQueued);
        }
        return best;
    }

    private void assertPool(String when, Set<Keccak256> expectedPending, Set<Keccak256> expectedQueued) {
        Assertions.assertAll(
                () -> Assertions.assertEquals(expectedPending, hashes(pool.getPendingTransactions()), "pending " + when),
                () -> Assertions.assertEquals(expectedQueued, hashes(pool.getQueuedTransactions()), "queued " + when));
    }

    private Set<Keccak256> nextBlockTemplateHashes(Block parent) {
        context.getMinerServer().buildBlockToMine(parent, false);
        Block template = context.getMinerServer().getLatestBlock().orElseThrow();
        Assertions.assertEquals(parent.getHash(), template.getParentHash());
        // every template ends with the REMASC transaction, which does not come from the pool
        return hashes(template.getTransactionsList().stream()
                .filter(t -> !(t instanceof RemascTransaction))
                .collect(Collectors.toList()));
    }

    private BigInteger stateNonce(Block block, Account account) {
        return context.getRepositoryLocator().snapshotAt(block.getHeader()).getNonce(account.getAddress());
    }

    private Coin balance(Block block, Account account) {
        return context.getRepositoryLocator().snapshotAt(block.getHeader()).getBalance(account.getAddress());
    }

    private Transaction tx(Account from, long nonce, long valueInWei) {
        return new TransactionBuilder()
                .sender(from)
                .receiver(receiver)
                .nonce(nonce)
                .value(BigInteger.valueOf(valueInWei))
                .gasPrice(BigInteger.ONE)
                .build();
    }

    private Block connect(Block parent, Transaction... txs) {
        Block block = executedChild(parent, txs);
        Assertions.assertEquals(ImportResult.IMPORTED_BEST, blockchain.tryToConnect(block));
        return block;
    }

    private Block connectSide(Block parent, Transaction... txs) {
        Block block = executedChild(parent, txs);
        Assertions.assertEquals(ImportResult.IMPORTED_NOT_BEST, blockchain.tryToConnect(block));
        return block;
    }

    private Block executedChild(Block parent, Transaction... txs) {
        Block block = blockGenerator.createChildBlock(parent, Arrays.asList(txs));
        context.getBlockExecutor().executeAndFillAll(block, parent.getHeader());
        block.seal();
        return block;
    }

    private static Set<Keccak256> hashes(List<Transaction> txs) {
        return txs.stream().map(Transaction::getHash).collect(Collectors.toSet());
    }

    private InputStream genesisJson() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode root = (ObjectNode) mapper.readTree(
                    getClass().getResourceAsStream("/genesis/rsk-unittests.json"));
            ObjectNode alloc = (ObjectNode) root.get("alloc");
            for (Account account : List.of(sender, otherSender)) {
                alloc.putObject(account.getAddress().toString()).put("balance", BALANCE_IN_WEI);
            }
            return new ByteArrayInputStream(mapper.writeValueAsString(root).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
