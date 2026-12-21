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
import co.rsk.core.RskAddress;
import co.rsk.core.genesis.TestGenesisLoader;
import co.rsk.net.TransactionGateway;
import co.rsk.rpc.ExecutionBlockRetriever;
import co.rsk.rpc.Web3InformationRetriever;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.TransactionBuilder;
import co.rsk.validators.BlockValidator;
import co.rsk.validators.DummyBlockValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.Blockchain;
import org.ethereum.core.ImportResult;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionPoolAddResult;
import org.ethereum.core.genesis.GenesisLoader;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.signature.Secp256k1;
import org.ethereum.crypto.signature.Secp256k1Service;
import org.ethereum.net.server.ChannelManager;
import org.ethereum.util.RskTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pending nonce with RSKIP-545 authorization tuples in pending set-code transactions, on a real chain: the reading
 * behind eth_getTransactionCount "pending" and the one pool admission uses.
 */
class TransactionPoolTupleNonceTest {
    private static final String BALANCE_IN_WEI = "1000000000000000000";
    // PUSH1 0 PUSH1 0 PUSH1 0 CREATE POP, twice, then STOP
    private static final String CREATES_TWICE = "600060006000f050600060006000f05000";
    private static final RskAddress DELEGATE = new RskAddress("00000000000000000000000000000000000000d1");

    @TempDir
    public Path tempDir;

    private final Account authority = new AccountBuilder().name("authority").build();
    private final Account sponsor = new AccountBuilder().name("sponsor").build();
    private final Account caller = new AccountBuilder().name("caller").build();
    private final Account contractAuthority = new AccountBuilder().name("contractAuthority").build();
    private final Account receiver = new AccountBuilder().name("receiver").build();
    private final List<Account> linked = accounts("linked", 20);
    private final BlockGenerator blockGenerator = new BlockGenerator();

    private RskTestContext context;
    private Blockchain blockchain;
    private TransactionPoolImpl pool;
    private Block genesis;

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void sponsorTuple_raisesThePendingNonceAndTheTxAtItIsPendingAndRelayed() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));

        ChannelManager channelManager = Mockito.mock(ChannelManager.class);
        Transaction next = transfer(authority, 1);
        Assertions.assertTrue(new TransactionGateway(channelManager, pool).receiveTransaction(next).pendingTransactionsWereAdded());

        Mockito.verify(channelManager).broadcastTransactions(ArgumentMatchers.eq(List.of(next)), ArgumentMatchers.anySet());
        Assertions.assertEquals(BigInteger.TWO, rpcPendingNonce(authority));
    }

    @Test
    void selfSponsoredTuple_raisesThePendingNonceTwice() {
        start(true);
        assertPending(setCode(authority, 0, authority, 1));

        Assertions.assertEquals(BigInteger.TWO, rpcPendingNonce(authority));
        assertPending(transfer(authority, 2));
    }

    @Test
    void chainedTuplesInOneTx_raiseThePendingNonceOncePerTuple() {
        start(true);
        assertPending(new TransactionBuilder()
                .transactionType(TransactionType.TYPE_4.getByteCode())
                .sender(sponsor).receiver(receiver).nonce(0)
                .gasPrice(BigInteger.TEN).gasLimit(BigInteger.valueOf(200_000))
                .authorization(authority, DELEGATE, BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)
                .authorization(authority, DELEGATE, BigInteger.ONE, Constants.REGTEST_CHAIN_ID)
                .build());

        Assertions.assertEquals(BigInteger.TWO, rpcPendingNonce(authority));
    }

    @Test
    void chainedTuplesInTwoTxs_raiseThePendingNonceOncePerTuple() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        assertPending(setCode(caller, 0, authority, 1));

        Assertions.assertEquals(BigInteger.TWO, rpcPendingNonce(authority));
    }

    @Test
    void tuplesInOneTxInDescendingOrder_raiseThePendingNonceOnceAsTheBlockDoes() {
        start(true);
        Transaction carrier = setCodeWithTuples(sponsor, 0, authority, 1, 0);
        assertPending(carrier);

        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
        connect(genesis, carrier);
        Assertions.assertEquals(BigInteger.ONE, stateNonce(authority.getAddress()));
    }

    @Test
    void tupleAboveTheNextNonce_doesNotRaiseIt() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 1));

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void delegateCreates_leaveThePendingNonceAsBefore() {
        start(true);
        connect(genesis, setCode(sponsor, 0, authority, 0));
        assertPending(call(caller, 0, authority.getAddress()));

        // a CREATE in delegated code moves the nonce only when the call runs; it is not predicted
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void queuedSetCodeTx_doesNotRaiseThePendingNonce() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(setCode(sponsor, 1, authority, 0)).queuedTransactionsWereAdded());

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void staleTuple_doesNotRaiseThePendingNonce() {
        start(true);
        connect(genesis, transfer(authority, 0));
        assertPending(setCode(sponsor, 0, authority, 0));

        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void tupleForAnotherChain_doesNotRaiseThePendingNonce() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0, (byte) 31));

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void universalChainIdTuple_raisesThePendingNonce() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0, (byte) 0));

        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void tupleForAnAccountWithContractCode_doesNotRaiseThePendingNonce() {
        start(true);
        assertPending(setCode(sponsor, 0, contractAuthority, 0));

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(contractAuthority));
    }

    @Test
    void tuple_stopsCountingWhenTheSetCodeTxIsRemoved() {
        start(true);
        Transaction sponsorTx = setCode(sponsor, 0, authority, 0);
        assertPending(sponsorTx);

        pool.removeTransactions(Collections.singletonList(sponsorTx));

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void tuple_stopsCountingWhenTheSetCodeTxIsReplacedByAPlainTx() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));

        assertPending(transfer(sponsor, 0, 1000, BigInteger.valueOf(100)));

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void tuple_stopsCountingWhenTheSetCodeTxIsSweptAsObsolete() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));

        pool.removeObsoleteTransactions(Long.MAX_VALUE);

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void tuple_countsAgainWhenAReorgPutsTheSetCodeTxBackInPending() {
        start(true);
        Transaction sponsorTx = setCode(sponsor, 0, authority, 0);
        assertPending(sponsorTx);
        Block withTuple = connect(genesis, sponsorTx);
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));

        Block heavier = blockGenerator.createChildBlock(genesis, Collections.emptyList(), Collections.emptyList(),
                withTuple.getDifficulty().asBigInteger().longValue() + 1, null);
        connectBlock(heavier, genesis);

        Assertions.assertEquals(List.of(sponsorTx), pool.getPendingTransactions());
        Assertions.assertEquals(BigInteger.ZERO, stateNonce(authority.getAddress()));
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void delegatedAuthorityTxAfterAPendingRedelegation_isAdmittedKeptAndMined() {
        start(true);
        Block delegated = connect(genesis, setCode(sponsor, 0, authority, 0));
        Transaction redelegation = setCode(caller, 0, authority, 1);
        assertPending(redelegation);
        Transaction authorityTx = transfer(authority, 2);

        assertPending(authorityTx);

        // an unrelated block must not drop it as gapped
        Block unrelated = connect(delegated, transfer(sponsor, 1));
        Assertions.assertTrue(pool.getPendingTransactions().contains(authorityTx));

        Block withTuple = connect(unrelated, redelegation);
        connect(withTuple, authorityTx);
        Assertions.assertEquals(BigInteger.valueOf(3), stateNonce(authority.getAddress()));
    }

    @Test
    void delegatedAuthorityTxAfterTwoPendingRedelegations_isKeptByAnUnrelatedBlock() {
        start(true);
        Block delegated = connect(genesis, setCode(sponsor, 0, authority, 0));
        assertPending(setCode(caller, 0, authority, 1));
        assertPending(setCode(sponsor, 1, authority, 2));
        Transaction authorityTx = transfer(authority, 3);
        assertPending(authorityTx);

        connect(delegated);

        Assertions.assertTrue(pool.getPendingTransactions().contains(authorityTx));
    }

    @Test
    void sponsorTxLeavingPending_movesTheAuthorityTxBackToQueuedOnTheNextBlock() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        Transaction authorityTx = transfer(authority, 1);
        assertPending(authorityTx);

        assertPending(transfer(sponsor, 0, 1000, BigInteger.valueOf(100)));
        connect(genesis);

        Assertions.assertTrue(pool.getQueuedTransactions().contains(authorityTx));
        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
        // filling the gap brings it back
        assertPending(transfer(authority, 0));
        Assertions.assertTrue(pool.getPendingTransactions().contains(authorityTx));
    }

    @Test
    void authorityTxReplacedAtAHigherPrice_isStillMovedBackToQueuedWhenTheSponsorTxLeaves() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        assertPending(transfer(authority, 1));
        Transaction replacement = transfer(authority, 1, 1000, BigInteger.valueOf(100));
        assertPending(replacement);

        assertPending(transfer(sponsor, 0, 1000, BigInteger.valueOf(100)));
        connect(genesis);

        Assertions.assertTrue(pool.getQueuedTransactions().contains(replacement));
        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void delegatedAuthorityTx_isDroppedOnTheNextBlockWhenTheRedelegationTxLeavesPending() {
        start(true);
        Block delegated = connect(genesis, setCode(sponsor, 0, authority, 0));
        Transaction redelegation = setCode(caller, 0, authority, 1);
        assertPending(redelegation);
        Transaction authorityTx = transfer(authority, 2);
        assertPending(authorityTx);

        pool.removeTransactions(Collections.singletonList(redelegation));
        connect(delegated);

        Assertions.assertFalse(pool.getPendingTransactions().contains(authorityTx));
        Assertions.assertFalse(pool.getQueuedTransactions().contains(authorityTx));
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void authorityTxArrivingBeforeTheSponsorTx_isPromotedWhenTheTupleArrives() {
        start(true);
        Transaction authorityTx = transfer(authority, 1);
        Assertions.assertTrue(pool.addTransaction(authorityTx).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, authority, 0));

        Assertions.assertTrue(result.getPendingTransactionsAdded().contains(authorityTx));
        Assertions.assertTrue(pool.getPendingTransactions().contains(authorityTx));
    }

    @Test
    void ownTxAfterASelfSponsoredTuple_isPromotedWhenTheSetCodeTxArrives() {
        start(true);
        Transaction afterTuple = transfer(authority, 2);
        Assertions.assertTrue(pool.addTransaction(afterTuple).queuedTransactionsWereAdded());

        assertPending(setCode(authority, 0, authority, 1));

        Assertions.assertTrue(pool.getPendingTransactions().contains(afterTuple));
    }

    @Test
    void setCodeTxPromotedAsItsSendersSuccessor_promotesTheAuthoritysQueuedTx() {
        start(true);
        Transaction authorityTx = transfer(authority, 1);
        Assertions.assertTrue(pool.addTransaction(authorityTx).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(setCode(sponsor, 1, authority, 0)).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(transfer(sponsor, 0));

        Assertions.assertTrue(result.getPendingTransactionsAdded().contains(authorityTx));
        Assertions.assertTrue(pool.getPendingTransactions().contains(authorityTx));
    }

    @Test
    void setCodeTxNamingManyAccounts_promotesTheirQueuedTxsUpToTheAccountSlots() {
        start(true);
        for (Account account : linked) {
            Assertions.assertTrue(pool.addTransaction(transfer(account, 1)).queuedTransactionsWereAdded());
        }
        int accountSlots = context.getRskSystemProperties().getNumOfAccountSlots();

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, linked, 0));

        Assertions.assertEquals(1 + accountSlots, result.getPendingTransactionsAdded().size());
        Assertions.assertEquals(linked.size() - accountSlots, pool.getQueuedTransactions().size());
    }

    @Test
    void queuedSetCodeTxsLinkedByTuples_promoteOnlyTheFirstThroughAnAuthority() {
        start(true);
        queueSetCodeTxsEachNamingTheNextAccount();

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, linked.get(0), 0));

        Assertions.assertEquals(2, result.getPendingTransactionsAdded().size());
        Assertions.assertEquals(linked.size() - 2, pool.getQueuedTransactions().size());
    }

    @Test
    void setCodeTxNamingAccountsWithQueuedSetCodeTxs_promotesOnlyOneOfThem() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(0), 1, linked.get(2), 0)).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(1), 1, linked.get(3), 0)).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, linked.subList(0, 2), 0));

        Assertions.assertEquals(2, result.getPendingTransactionsAdded().size());
        Assertions.assertEquals(1, pool.getQueuedTransactions().size());
    }

    @Test
    void authorityWithTwoQueuedSetCodeTxsInARow_promotesOnlyTheFirst() {
        start(true);
        Transaction first = setCode(authority, 1, linked.get(0), 0);
        Assertions.assertTrue(pool.addTransaction(first).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(setCode(authority, 2, linked.get(1), 0)).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, authority, 0));

        Assertions.assertEquals(2, result.getPendingTransactionsAdded().size());
        Assertions.assertTrue(result.getPendingTransactionsAdded().contains(first));
        Assertions.assertEquals(1, pool.getQueuedTransactions().size());
    }

    @Test
    void authorityWithQueuedTxsInARow_promotesThemAllWhenTheTupleArrives() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(transfer(authority, 1)).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(transfer(authority, 2)).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, authority, 0));

        Assertions.assertEquals(3, result.getPendingTransactionsAdded().size());
        Assertions.assertTrue(pool.getQueuedTransactions().isEmpty());
    }

    @Test
    void sendersSuccessorsAndAnAuthoritysQueuedTxs_arePromotedUpToTheAccountSlotsTogether() {
        start(true);
        int accountSlots = context.getRskSystemProperties().getNumOfAccountSlots();
        for (int nonce = 1; nonce <= 3; nonce++) {
            Assertions.assertTrue(pool.addTransaction(transfer(sponsor, nonce)).queuedTransactionsWereAdded());
        }
        for (int nonce = 1; nonce < accountSlots; nonce++) {
            Assertions.assertTrue(pool.addTransaction(transfer(authority, nonce)).queuedTransactionsWereAdded());
        }

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, authority, 0));

        Assertions.assertEquals(1 + accountSlots, result.getPendingTransactionsAdded().size());
        Assertions.assertEquals(2, pool.getQueuedTransactions().size());
    }

    @Test
    void authoritysQueuedSuccessorAtANonceAnotherTupleClaims_isPromotedAfterItsPredecessor() {
        start(true);
        assertPending(setCode(caller, 0, authority, 2));
        Assertions.assertTrue(pool.addTransaction(transfer(authority, 1)).queuedTransactionsWereAdded());
        Transaction successor = transfer(authority, 2);
        Assertions.assertTrue(pool.addTransaction(successor).queuedTransactionsWereAdded());

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, authority, 0));

        Assertions.assertTrue(result.getPendingTransactionsAdded().contains(successor));
        Assertions.assertTrue(pool.getQueuedTransactions().isEmpty());
    }

    @Test
    void authoritiesWhoseQueuedTxsCannotBePaid_areTriedUpToTheAccountSlots() {
        start(true);
        // admitted as queued, refused as pending: the value plus the gas exceeds the balance
        long wholeBalanceInWei = Long.parseLong(BALANCE_IN_WEI);
        for (Account account : linked) {
            Assertions.assertTrue(pool.addTransaction(transfer(account, 1, wholeBalanceInWei, BigInteger.ONE)).queuedTransactionsWereAdded());
        }
        int accountSlots = context.getRskSystemProperties().getNumOfAccountSlots();

        TransactionPoolAddResult result = pool.addTransaction(setCode(sponsor, 0, linked, 0));

        Assertions.assertEquals(1, result.getPendingTransactionsAdded().size());
        Assertions.assertEquals(linked.size() - accountSlots, pool.getQueuedTransactions().size());
    }

    @Test
    void blockPromotingAQueuedSetCodeTx_promotesNoLinkedSetCodeTx() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(setCode(authority, 1, linked.get(0), 0)).queuedTransactionsWereAdded());
        queueSetCodeTxsEachNamingTheNextAccount();

        // the block delegates the authority and consumes its nonce 0, so the pool promotes its queued set-code tx
        connect(genesis, setCode(sponsor, 0, authority, 0));

        Assertions.assertEquals(1, pool.getPendingTransactions().size());
        Assertions.assertEquals(linked.size() - 1, pool.getQueuedTransactions().size());
    }

    @Test
    void blockMakingSeveralQueuedSetCodeTxsExecutable_promotesOnePerBlock() {
        start(true);
        List<Account> delegated = linked.subList(0, 3);
        for (int i = 0; i < delegated.size(); i++) {
            Assertions.assertTrue(pool.addTransaction(setCode(delegated.get(i), 1, linked.get(10 + i), 0)).queuedTransactionsWereAdded());
        }

        // the block delegates the three accounts and consumes their nonce 0, so each queued tx becomes the one that executes next
        Block delegating = connect(genesis, setCode(sponsor, 0, delegated, 0));
        Assertions.assertEquals(1, pool.getPendingTransactions().size());
        Assertions.assertEquals(2, pool.getQueuedTransactions().size());

        Block next = connect(delegating);
        Assertions.assertEquals(2, pool.getPendingTransactions().size());
        Assertions.assertEquals(1, pool.getQueuedTransactions().size());

        connect(next);
        Assertions.assertEquals(3, pool.getPendingTransactions().size());
        Assertions.assertEquals(0, pool.getQueuedTransactions().size());
    }

    @Test
    void blockMakingQueuedPlainAndSetCodeTxsExecutable_promotesEveryPlainTxAndOneSetCodeTx() {
        start(true);
        List<Account> delegated = linked.subList(0, 5);
        for (int i = 0; i < 3; i++) {
            Assertions.assertTrue(pool.addTransaction(transfer(delegated.get(i), 1)).queuedTransactionsWereAdded());
        }
        for (int i = 3; i < 5; i++) {
            Assertions.assertTrue(pool.addTransaction(setCode(delegated.get(i), 1, linked.get(10 + i), 0)).queuedTransactionsWereAdded());
        }

        connect(genesis, setCode(sponsor, 0, delegated, 0));

        Assertions.assertEquals(3, pool.getPendingTransactions().stream().filter(tx -> !tx.isType4()).count());
        Assertions.assertEquals(1, pool.getPendingTransactions().stream().filter(Transaction::isType4).count());
        Assertions.assertEquals(1, pool.getQueuedTransactions().size());
    }

    @Test
    void blockPromotingAQueuedSetCodeTxAndReturningTxsToPending_promotesNoOtherQueuedSetCodeTx() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(0), 1, linked.get(10), 0)).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(1), 1, linked.get(11), 0)).queuedTransactionsWereAdded());
        Transaction returned = transfer(linked.get(0), 0);
        Block withTransfer = connect(genesis, returned);

        // the heavier sibling delegates linked.get(1), whose queued tx is promoted, and returns the transfer to pending
        Block heavier = blockGenerator.createChildBlock(genesis, List.of(setCode(sponsor, 0, linked.get(1), 0)), Collections.emptyList(),
                withTransfer.getDifficulty().asBigInteger().longValue() + 1, null);
        connectBlock(heavier, genesis);

        Assertions.assertEquals(2, pool.getPendingTransactions().size());
        Assertions.assertTrue(pool.getPendingTransactions().contains(returned));
        Assertions.assertEquals(1, pool.getQueuedTransactions().size());
    }

    @Test
    void txsAddedAfterABlock_promoteAQueuedSetCodeTxEach() {
        start(true);
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(0), 1, linked.get(10), 0)).queuedTransactionsWereAdded());
        Assertions.assertTrue(pool.addTransaction(setCode(linked.get(1), 1, linked.get(11), 0)).queuedTransactionsWereAdded());
        connect(genesis);

        Assertions.assertEquals(2, pool.addTransaction(setCode(sponsor, 0, linked.get(0), 0)).getPendingTransactionsAdded().size());
        Assertions.assertEquals(2, pool.addTransaction(setCode(caller, 0, linked.get(1), 0)).getPendingTransactionsAdded().size());
        Assertions.assertEquals(0, pool.getQueuedTransactions().size());
    }

    @Test
    void reorgReturningSetCodeTxsToPending_promotesOneQueuedSetCodeTxOfTheirAuthorities() {
        start(true);
        List<Transaction> returned = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Assertions.assertTrue(pool.addTransaction(setCode(linked.get(i), 1, linked.get(10 + i), 0)).queuedTransactionsWereAdded());
            // a tuple to the zero address consumes the authority's nonce 0 and leaves it without delegation
            returned.add(new TransactionBuilder()
                    .transactionType(TransactionType.TYPE_4.getByteCode())
                    .sender(linked.get(5 + i)).receiver(receiver).nonce(0)
                    .gasPrice(BigInteger.TEN).gasLimit(BigInteger.valueOf(100_000))
                    .authorization(linked.get(i), RskAddress.ZERO_ADDRESS, BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)
                    .build());
        }
        Block withSetCodeTxs = connect(genesis, returned.toArray(new Transaction[0]));
        Assertions.assertEquals(3, pool.getQueuedTransactions().size());

        Block heavier = blockGenerator.createChildBlock(genesis, Collections.emptyList(), Collections.emptyList(),
                withSetCodeTxs.getDifficulty().asBigInteger().longValue() + 1, null);
        connectBlock(heavier, genesis);

        Assertions.assertTrue(pool.getPendingTransactions().containsAll(returned));
        Assertions.assertEquals(returned.size() + 1, pool.getPendingTransactions().size());
        Assertions.assertEquals(2, pool.getQueuedTransactions().size());
    }

    @Test
    void reorgReturningTxsToPending_promotesOneQueuedSetCodeTxOfTheirSenders() {
        start(true);
        List<Transaction> returned = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Assertions.assertTrue(pool.addTransaction(setCode(linked.get(i), 1, linked.get(10 + i), 0)).queuedTransactionsWereAdded());
            returned.add(transfer(linked.get(i), 0));
        }
        Block withTransfers = connect(genesis, returned.toArray(new Transaction[0]));
        Assertions.assertEquals(3, pool.getQueuedTransactions().size());

        Block heavier = blockGenerator.createChildBlock(genesis, Collections.emptyList(), Collections.emptyList(),
                withTransfers.getDifficulty().asBigInteger().longValue() + 1, null);
        connectBlock(heavier, genesis);

        Assertions.assertTrue(pool.getPendingTransactions().containsAll(returned));
        Assertions.assertEquals(returned.size() + 1, pool.getPendingTransactions().size());
        Assertions.assertEquals(2, pool.getQueuedTransactions().size());
    }

    @Test
    void tupleAtTheNonceOfTheAccountsOwnPendingTx_raisesItOnce() {
        start(true);
        assertPending(transfer(authority, 0));
        assertPending(setCode(sponsor, 0, authority, 0));

        // whichever runs first takes nonce 0; the other fails, so the account ends at 1 either way
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(authority));
    }

    @Test
    void queuedSetCodeTx_recoversNoTuple() {
        start(true);
        Transaction queuedTx = setCode(sponsor, 1, authority, 0);

        List<Boolean> lockHeldPerTupleRecovery = tupleRecoveries(queuedTx,
                () -> Assertions.assertTrue(pool.addTransaction(queuedTx).queuedTransactionsWereAdded()));

        Assertions.assertEquals(List.of(), lockHeldPerTupleRecovery);
    }

    // runs the action with a recording secp256k1 service; one entry per recovery of tx's tuple: whether the pool lock was held
    private List<Boolean> tupleRecoveries(Transaction tx, Runnable action) {
        byte[] tupleHash = tx.getAuthorizationList().get(0).getSigningHash();
        Secp256k1Service real = Secp256k1.getInstance();
        List<Boolean> lockHeld = new ArrayList<>();
        Secp256k1Service recording = Mockito.mock(Secp256k1Service.class, invocation -> {
            if ("signatureToKey".equals(invocation.getMethod().getName())
                    && Arrays.equals((byte[]) invocation.getArgument(0), tupleHash)) {
                lockHeld.add(Thread.holdsLock(pool));
            }
            try {
                return invocation.getMethod().invoke(real, invocation.getArguments());
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        try (MockedStatic<Secp256k1> secp256k1 = Mockito.mockStatic(Secp256k1.class)) {
            secp256k1.when(Secp256k1::getInstance).thenReturn(recording);
            action.run();
        }
        return lockHeld;
    }

    @Test
    void ownSetCodeTxWithItsOwnTupleBelowItsNonce_goesBackToQueuedWhenTheSponsorTupleLeaves() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        // RSKIP-545 applies the tuple after the sender's increment, so a sender's own tuple at 0 in its tx at 1 never applies
        Transaction ownSetCode = setCode(authority, 1, authority, 0);
        assertPending(ownSetCode);

        assertPending(transfer(sponsor, 0, 1000, BigInteger.valueOf(100)));
        connect(genesis);

        Assertions.assertTrue(pool.getQueuedTransactions().contains(ownSetCode));
        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void pendingStateTakenBeforeABlock_givesTheNonceAfterItForATupleTheBlockApplied() {
        start(true);
        Transaction sponsorTx = setCode(sponsor, 0, authority, 0);
        assertPending(sponsorTx);
        PendingState taken = pool.getPendingState();

        connect(genesis, sponsorTx);

        Assertions.assertEquals(BigInteger.ONE, taken.getNonce(authority.getAddress()));
    }

    @Test
    void pendingStateTakenBeforeABlock_givesTheNonceAfterItForTxsTheBlockMined() {
        start(true);
        Transaction first = transfer(caller, 0);
        Transaction second = transfer(caller, 1);
        assertPending(first);
        assertPending(second);
        PendingState taken = pool.getPendingState();

        connect(genesis, first, second);

        Assertions.assertEquals(BigInteger.TWO, taken.getNonce(caller.getAddress()));
    }

    @Test
    void delegatedAuthorityTx_isDroppedOnTheBlockThatUsesItsCarriersNonceWithoutTheTuple() {
        start(true);
        Block delegated = connect(genesis, setCode(sponsor, 0, authority, 0));
        assertPending(setCode(caller, 0, authority, 1));
        Transaction authorityTx = transfer(authority, 2);
        assertPending(authorityTx);

        // the caller's nonce 0 is used by another tx, so the carrier's tuple never applies
        connect(delegated, transfer(caller, 0, 5000, BigInteger.ONE));

        Assertions.assertFalse(pool.getPendingTransactions().contains(authorityTx));
        Assertions.assertFalse(pool.getQueuedTransactions().contains(authorityTx));
    }

    @Test
    void txAdmittedThroughANestedCarrier_goesBackToQueuedOnTheSameBlockAsItsCarrier() {
        start(true);
        // the sponsor's tuple admits the caller's set-code tx, whose tuple admits the authority's tx
        assertPending(setCode(sponsor, 0, caller, 0));
        Transaction nestedCarrier = setCode(caller, 1, authority, 0);
        assertPending(nestedCarrier);
        Transaction authorityTx = transfer(authority, 1);
        assertPending(authorityTx);

        assertPending(transfer(sponsor, 0, 1000, BigInteger.valueOf(100)));
        connect(genesis);

        Assertions.assertTrue(pool.getQueuedTransactions().contains(nestedCarrier));
        Assertions.assertTrue(pool.getQueuedTransactions().contains(authorityTx));
        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    @Test
    void accountWithoutTuples_keepsTheBasePendingNonce() {
        start(true);
        assertPending(setCode(sponsor, 0, authority, 0));
        assertPending(transfer(caller, 0));
        assertPending(transfer(caller, 1));
        Assertions.assertTrue(pool.addTransaction(transfer(caller, 3)).queuedTransactionsWereAdded());

        Assertions.assertEquals(BigInteger.TWO, rpcPendingNonce(caller));
        Assertions.assertEquals(BigInteger.ONE, rpcPendingNonce(sponsor));
    }

    @Test
    void beforeRskip545_thePendingNonceIsAsBefore() {
        start(false);
        Assertions.assertFalse(pool.addTransaction(setCode(sponsor, 0, authority, 0)).transactionsWereAdded());

        Assertions.assertEquals(BigInteger.ZERO, rpcPendingNonce(authority));
    }

    // linked.get(i)'s queued set-code tx carries the tuple that makes linked.get(i + 1)'s queued tx executable
    private void queueSetCodeTxsEachNamingTheNextAccount() {
        for (int i = 0; i + 1 < linked.size(); i++) {
            Assertions.assertTrue(pool.addTransaction(setCode(linked.get(i), 1, linked.get(i + 1), 0)).queuedTransactionsWereAdded());
        }
    }

    private Transaction setCode(Account sender, long nonce, List<Account> authorizing, long authorityNonce) {
        TransactionBuilder builder = new TransactionBuilder()
                .transactionType(TransactionType.TYPE_4.getByteCode())
                .sender(sender)
                .receiver(receiver)
                .nonce(nonce)
                .gasPrice(BigInteger.TEN)
                .gasLimit(BigInteger.valueOf(100_000L + 25_000L * authorizing.size()));
        for (Account account : authorizing) {
            builder.authorization(account, DELEGATE, BigInteger.valueOf(authorityNonce), Constants.REGTEST_CHAIN_ID);
        }
        return builder.build();
    }

    private Transaction setCodeWithTuples(Account sender, long nonce, Account authorizing, long... authorityNonces) {
        TransactionBuilder builder = new TransactionBuilder()
                .transactionType(TransactionType.TYPE_4.getByteCode())
                .sender(sender)
                .receiver(receiver)
                .nonce(nonce)
                .gasPrice(BigInteger.TEN)
                .gasLimit(BigInteger.valueOf(100_000L + 25_000L * authorityNonces.length));
        for (long authorityNonce : authorityNonces) {
            builder.authorization(authorizing, DELEGATE, BigInteger.valueOf(authorityNonce), Constants.REGTEST_CHAIN_ID);
        }
        return builder.build();
    }

    private static List<Account> accounts(String name, int count) {
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            accounts.add(new AccountBuilder().name(name + i).build());
        }
        return accounts;
    }

    private void assertPending(Transaction tx) {
        TransactionPoolAddResult result = pool.addTransaction(tx);
        Assertions.assertTrue(result.pendingTransactionsWereAdded(), () -> "not pending: " + result.getErrorMessage());
    }

    private void start(boolean rskip545Active) {
        String rskip545 = rskip545Active ? "0" : "1000000";
        context = new RskTestContext(tempDir, "--regtest", "-Xblockchain.config.consensusRules.rskip545=" + rskip545) {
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
        Assertions.assertEquals(rskip545Active, context.getRskSystemProperties().getActivationConfig()
                .isActive(ConsensusRule.RSKIP545, 1));
        blockchain = context.getBlockchain();
        pool = (TransactionPoolImpl) context.getTransactionPool();
        genesis = blockchain.getBestBlock();
        // not calling start() to avoid creating cleaner threads
        pool.processBest(genesis);
    }

    // the reading behind eth_getTransactionCount(addr, "pending")
    private BigInteger rpcPendingNonce(Account account) {
        Web3InformationRetriever retriever = new Web3InformationRetriever(
                pool, blockchain, context.getRepositoryLocator(), Mockito.mock(ExecutionBlockRetriever.class));
        return retriever.getInformationProvider("pending").getNonce(account.getAddress());
    }

    private BigInteger stateNonce(RskAddress address) {
        return context.getRepositoryLocator().snapshotAt(blockchain.getBestBlock().getHeader()).getNonce(address);
    }

    private Transaction setCode(Account sender, long nonce, Account authorizing, long authorityNonce) {
        return setCode(sender, nonce, authorizing, authorityNonce, Constants.REGTEST_CHAIN_ID);
    }

    private Transaction setCode(Account sender, long nonce, Account authorizing, long authorityNonce, byte tupleChainId) {
        return new TransactionBuilder()
                .transactionType(TransactionType.TYPE_4.getByteCode())
                .sender(sender)
                .receiver(receiver)
                .nonce(nonce)
                .gasPrice(BigInteger.TEN)
                .gasLimit(BigInteger.valueOf(100_000))
                .authorization(authorizing, DELEGATE, BigInteger.valueOf(authorityNonce), tupleChainId)
                .build();
    }

    private Transaction transfer(Account sender, long nonce) {
        return transfer(sender, nonce, 1000, BigInteger.ONE);
    }

    private Transaction transfer(Account sender, long nonce, long valueInWei, BigInteger gasPrice) {
        return new TransactionBuilder()
                .sender(sender)
                .receiver(receiver)
                .nonce(nonce)
                .value(BigInteger.valueOf(valueInWei))
                .gasPrice(gasPrice)
                .build();
    }

    private Transaction call(Account sender, long nonce, RskAddress to) {
        return new TransactionBuilder()
                .sender(sender)
                .receiverAddress(to.getBytes())
                .nonce(nonce)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(300_000))
                .build();
    }

    private Block connect(Block parent, Transaction... txs) {
        Block block = blockGenerator.createChildBlock(parent, Arrays.asList(txs));
        connectBlock(block, parent);
        return block;
    }

    private void connectBlock(Block block, Block parent) {
        context.getBlockExecutor().executeAndFillAll(block, parent.getHeader());
        block.seal();
        Assertions.assertEquals(ImportResult.IMPORTED_BEST, blockchain.tryToConnect(block));
    }

    private InputStream genesisJson() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode root = (ObjectNode) mapper.readTree(
                    getClass().getResourceAsStream("/genesis/rsk-unittests.json"));
            ObjectNode alloc = (ObjectNode) root.get("alloc");
            List<Account> funded = new ArrayList<>(List.of(authority, sponsor, caller));
            funded.addAll(linked);
            for (Account account : funded) {
                alloc.putObject(account.getAddress().toString()).put("balance", BALANCE_IN_WEI);
            }
            addContract(alloc, DELEGATE, CREATES_TWICE);
            // an address whose key is known but which holds contract code: RSKIP-545 step 4 skips its tuples
            addContract(alloc, contractAuthority.getAddress(), "00");
            return new ByteArrayInputStream(mapper.writeValueAsString(root).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void addContract(ObjectNode alloc, RskAddress address, String code) {
        ObjectNode account = alloc.putObject(address.toString());
        account.put("balance", "0");
        ObjectNode contract = account.putObject("contract");
        contract.put("code", code);
        contract.putObject("data");
    }
}
