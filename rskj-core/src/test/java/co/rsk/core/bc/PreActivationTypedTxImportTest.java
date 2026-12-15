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

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.test.World;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import com.typesafe.config.ConfigValueFactory;
import org.ethereum.config.Constants;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class PreActivationTypedTxImportTest {

    // Height of the block under test: a rule configured here is active for it, one block later is not
    private static final long BLOCK_HEIGHT = 1;
    private static final long ACTIVE = BLOCK_HEIGHT;
    private static final long INACTIVE = BLOCK_HEIGHT + 1;
    private static final RskAddress RECEIVER = new RskAddress("0x00000000000000000000000000000000000000aa");
    private static final RskAddress DELEGATE = new RskAddress("0x0000000000000000000000000000000000000003");
    private static final byte CHAIN_ID = Constants.REGTEST_CHAIN_ID;
    private static final short[] ONE_PARALLEL_SUBLIST = new short[]{1};

    @ParameterizedTest(name = "{0}, parallel={1}")
    @MethodSource("typedTxsAndExecutionPaths")
    void typedTx_beforeRskip543_interruptsBlock(TransactionType type, boolean parallel) {
        World world = newWorld(INACTIVE, INACTIVE, INACTIVE, parallel);
        assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidation(world, type));
    }

    @ParameterizedTest(name = "{0}, parallel={1}")
    @MethodSource("typedTxsAndExecutionPaths")
    void typedTx_beforeRskip546_interruptsBlock(TransactionType type, boolean parallel) {
        // RSKIP-545 cannot activate before RSKIP-546, so it stays inactive with RSKIP-546
        World world = newWorld(ACTIVE, INACTIVE, INACTIVE, parallel);

        assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidation(world, type));
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void type4Tx_beforeRskip545_interruptsBlock(boolean parallel) {
        // RSKIP-543 and RSKIP-546 active: only the RSKIP-545 gate stands between the type-4 tx and execution
        World world = newWorld(ACTIVE, INACTIVE, ACTIVE, parallel);

        assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidation(world, TransactionType.TYPE_4));
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void legacyTx_beforeActivation_doesNotInterruptBlock(boolean parallel) {
        World world = newWorld(INACTIVE, INACTIVE, INACTIVE, parallel);

        assertNotEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidation(world, TransactionType.LEGACY));
    }

    @ParameterizedTest(name = "{0}, parallel={1}")
    @MethodSource("typedTxsAndExecutionPaths")
    void typedTx_atActivation_doesNotInterruptBlock(TransactionType type, boolean parallel) {
        World world = newWorld(ACTIVE, ACTIVE, ACTIVE, parallel);

        assertNotEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidation(world, type));
    }

    static Stream<Arguments> typedTxsAndExecutionPaths() {
        return Stream.of(
                Arguments.of(TransactionType.TYPE_1, false), Arguments.of(TransactionType.TYPE_1, true),
                Arguments.of(TransactionType.TYPE_2, false), Arguments.of(TransactionType.TYPE_2, true),
                Arguments.of(TransactionType.TYPE_4, false), Arguments.of(TransactionType.TYPE_4, true));
    }

    @ParameterizedTest(name = "{0}, rskip543={1}, rskip545={2}, rskip546={3}")
    @MethodSource("preActivationTypedTxs")
    void typedTx_beforeActivation_inParallelSublist_interruptsBlock(
            TransactionType type, long rskip543Activation, long rskip545Activation, long rskip546Activation) {
        World world = newWorld(rskip543Activation, rskip545Activation, rskip546Activation, true);

        assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidationInOneParallelSublist(world, type));
    }

    @Test
    void legacyTx_beforeActivation_inParallelSublist_doesNotInterruptBlock() {
        World world = newWorld(INACTIVE, INACTIVE, INACTIVE, true);

        assertNotEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidationInOneParallelSublist(world, TransactionType.LEGACY));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void typedTx_atActivation_inParallelSublist_doesNotInterruptBlock(TransactionType type) {
        World world = newWorld(ACTIVE, ACTIVE, ACTIVE, true);

        assertNotEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, executeAsValidationInOneParallelSublist(world, type));
    }

    static Stream<Arguments> preActivationTypedTxs() {
        return Stream.of(
                Arguments.of(TransactionType.TYPE_1, INACTIVE, INACTIVE, INACTIVE),
                Arguments.of(TransactionType.TYPE_2, INACTIVE, INACTIVE, INACTIVE),
                Arguments.of(TransactionType.TYPE_4, INACTIVE, INACTIVE, INACTIVE),
                // RSKIP-543 active, RSKIP-546 inactive: RSKIP-545 cannot activate before RSKIP-546
                Arguments.of(TransactionType.TYPE_1, ACTIVE, INACTIVE, INACTIVE),
                Arguments.of(TransactionType.TYPE_2, ACTIVE, INACTIVE, INACTIVE),
                Arguments.of(TransactionType.TYPE_4, ACTIVE, INACTIVE, INACTIVE),
                // RSKIP-543 and RSKIP-546 active: only the RSKIP-545 gate rejects the type-4 tx
                Arguments.of(TransactionType.TYPE_4, ACTIVE, INACTIVE, ACTIVE));
    }

    private static BlockResult executeAsValidation(World world, TransactionType type) {
        Block genesis = world.getBlockChain().getBestBlock();
        Transaction tx = tx(type, world.getAccountByName("sender"), world.getAccountByName("authority"));
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(genesis)
                .transactions(List.of(tx))
                .buildWithoutExecution();

        return execute(world, genesis, block, tx);
    }

    private static BlockResult executeAsValidationInOneParallelSublist(World world, TransactionType type) {
        Block genesis = world.getBlockChain().getBestBlock();
        Transaction tx = tx(type, world.getAccountByName("sender"), world.getAccountByName("authority"));
        // a sublist gets a share of the block gas limit, so the block needs room for the tx
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(genesis)
                .transactions(List.of(tx))
                .gasLimit(BigInteger.valueOf(40_000_000))
                .buildWithoutExecution();
        block.getHeader().setTxExecutionSublistsEdges(ONE_PARALLEL_SUBLIST);

        return execute(world, genesis, block, tx);
    }

    private static BlockResult execute(World world, Block parent, Block block, Transaction tx) {
        assertEquals(BLOCK_HEIGHT, block.getNumber());
        assertEquals(List.of(tx), block.getTransactionsList(), "the block must still hold the tx");

        return world.getBlockExecutor().execute(null, 0, block, parent.getHeader(), false, false, false);
    }

    private static Transaction tx(TransactionType type, Account sender, Account authority) {
        var builder = Transaction.builder().nonce(BigInteger.ZERO).gasLimit(BigInteger.valueOf(100_000)).receiveAddress(RECEIVER).value(Coin.valueOf(1));
        if (type == TransactionType.LEGACY) {
            builder.gasPrice(Coin.valueOf(1)).chainId(CHAIN_ID);
        } else {
            builder.type(type).chainId(CHAIN_ID).accessList(Rskip545TestSupport.EMPTY_ACCESS_LIST);
            if (type == TransactionType.TYPE_1) {
                builder.gasPrice(Coin.valueOf(1));
            } else {
                builder.maxPriorityFeePerGas(Coin.valueOf(1)).maxFeePerGas(Coin.valueOf(1));
            }
        }
        if (type == TransactionType.TYPE_4) {
            builder.authorizationList(List.of(Rskip545TestSupport.createSignedAuthorization(authority.getEcKey(), DELEGATE, BigInteger.ZERO, CHAIN_ID)));
        }
        Transaction tx = builder.build();
        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private static World newWorld(long rskip543Activation, long rskip545Activation, long rskip546Activation, boolean parallel) {
        TestSystemProperties config = new TestSystemProperties(rawConfig -> rawConfig
                .withValue("blockchain.config.consensusRules.rskip543", ConfigValueFactory.fromAnyRef(rskip543Activation))
                .withValue("blockchain.config.consensusRules.rskip545", ConfigValueFactory.fromAnyRef(rskip545Activation))
                .withValue("blockchain.config.consensusRules.rskip546", ConfigValueFactory.fromAnyRef(rskip546Activation))
                .withValue("blockchain.config.consensusRules.rskip144", ConfigValueFactory.fromAnyRef(parallel ? 0 : -1))
                .withValue("blockchain.config.consensusRules.rskip351", ConfigValueFactory.fromAnyRef(0)));
        World world = new World(config);
        world.saveAccount("sender", new AccountBuilder(world).name("sender").balance(Coin.valueOf(1_000_000_000_000L)).build());
        world.saveAccount("authority", new AccountBuilder(world).name("authority").build());
        return world;
    }
}
