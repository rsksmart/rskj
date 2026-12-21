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
import co.rsk.mine.MinerUtils;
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
import org.ethereum.util.RskTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void queuedTransactionAtStateNonceBecomesPendingAfterBlockFromOutsideThePool() {
        Transaction queued = tx(sender, 1, 1000);
        Transaction control = tx(otherSender, 0, 1000);
        Assertions.assertEquals(SENDER_NONCE_1_HASH, queued.getHash());
        Assertions.assertTrue(pool.addTransaction(queued).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(control).pendingTransactionsWereAdded());

        // a transaction the pool never held consumes the sender's nonce 0
        Block block = connect(genesis, tx(sender, 0, 2000));
        Assertions.assertEquals(BigInteger.ONE, stateNonce(block, sender));

        Set<Keccak256> expected = Set.of(SENDER_NONCE_1_HASH, control.getHash());
        Assertions.assertAll(
                () -> Assertions.assertEquals(expected, hashes(pool.getPendingTransactions()), "pending"),
                () -> Assertions.assertEquals(
                        expected,
                        hashes(new MinerUtils().getAllTransactions(pool, context.getReceivedTxSignatureCache())),
                        "miner selection"),
                () -> Assertions.assertTrue(pool.getQueuedTransactions().isEmpty(), "queued"));
    }

    @Test
    void queuedSuccessorsArePromotedWithTheTransactionAtStateNonce() {
        Transaction first = tx(sender, 1, 1000);
        Transaction second = tx(sender, 2, 1000);
        Assertions.assertEquals(SENDER_NONCE_1_HASH, first.getHash());
        Assertions.assertEquals(SENDER_NONCE_2_HASH, second.getHash());
        Assertions.assertTrue(pool.addTransaction(second).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(first).queuedTransactionsWereAdded());

        // a transaction the pool never held consumes the sender's nonce 0
        Block block = connect(genesis, tx(sender, 0, 2000));
        Assertions.assertEquals(BigInteger.ONE, stateNonce(block, sender));

        Assertions.assertAll(
                () -> Assertions.assertEquals(
                        Set.of(SENDER_NONCE_1_HASH, SENDER_NONCE_2_HASH), hashes(pool.getPendingTransactions()), "pending"),
                () -> Assertions.assertTrue(pool.getQueuedTransactions().isEmpty(), "queued"));
    }

    @Test
    void queuedTransactionAtStateNonceThatCannotPayIsDroppedAndItsSuccessorStaysQueued() {
        Transaction first = tx(sender, 1, 1000);
        Transaction second = tx(sender, 2, 1000);
        Assertions.assertEquals(SENDER_NONCE_1_HASH, first.getHash());
        Assertions.assertEquals(SENDER_NONCE_2_HASH, second.getHash());
        Assertions.assertTrue(pool.addTransaction(second).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(first).queuedTransactionsWereAdded());

        // a transaction the pool never held consumes the sender's nonce 0 and leaves 1000 wei,
        // less than the 21000 wei of gas the nonce 1 transaction needs
        Block block = connect(genesis, tx(sender, 0, 999_999_999_999_978_000L));
        Assertions.assertEquals(BigInteger.ONE, stateNonce(block, sender));
        Assertions.assertEquals(Coin.valueOf(1000), balance(block, sender));

        Assertions.assertAll(
                () -> Assertions.assertTrue(pool.getPendingTransactions().isEmpty(), "pending"),
                () -> Assertions.assertEquals(
                        Set.of(SENDER_NONCE_2_HASH), hashes(pool.getQueuedTransactions()), "queued"));
    }

    @Test
    void gappedQueuedTransactionStaysQueuedAndAgesOut() {
        Transaction gapped = tx(sender, 2, 1000);
        Assertions.assertEquals(SENDER_NONCE_2_HASH, gapped.getHash());
        Assertions.assertTrue(pool.addTransaction(gapped).queuedTransactionsWereAdded());
        Assertions.assertEquals(OUTDATED_THRESHOLD_IN_BLOCKS, context.getRskSystemProperties().txOutdatedThreshold());

        // the sender's state nonce stays 0, so the gap never closes
        Block best = genesis;
        for (int i = 0; i < OUTDATED_THRESHOLD_IN_BLOCKS; i++) {
            best = connect(best);
            Assertions.assertTrue(pool.getPendingTransactions().isEmpty(), "pending at block " + best.getNumber());
            Assertions.assertEquals(
                    Set.of(SENDER_NONCE_2_HASH), hashes(pool.getQueuedTransactions()), "queued at block " + best.getNumber());
        }

        // one block past the threshold the age cleaner drops it, which it would not if each block re-admitted it
        connect(best);
        Assertions.assertTrue(pool.getPendingTransactions().isEmpty(), "pending");
        Assertions.assertTrue(pool.getQueuedTransactions().isEmpty(), "queued");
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
        Block block = blockGenerator.createChildBlock(parent, Arrays.asList(txs));
        context.getBlockExecutor().executeAndFillAll(block, parent.getHeader());
        block.seal();
        Assertions.assertEquals(ImportResult.IMPORTED_BEST, blockchain.tryToConnect(block));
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
