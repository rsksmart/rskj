/*
 * This file is part of RskJ
 * Copyright (C) 2017 RSK Labs Ltd.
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

import co.rsk.config.RskSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.crypto.Keccak256;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import co.rsk.net.TransactionValidationResult;
import co.rsk.net.handler.TxPendingValidator;
import co.rsk.net.handler.quota.TxQuotaChecker;
import com.google.common.annotations.VisibleForTesting;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.EventDispatchThread;
import org.ethereum.core.SignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionPool;
import org.ethereum.core.TransactionPoolAddResult;
import org.ethereum.core.TransactionSet;
import org.ethereum.db.BlockStore;
import org.ethereum.listener.EthereumListener;
import org.ethereum.listener.GasPriceTracker;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.GasCost;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.ethereum.util.BIUtil.toBI;

/**
 * Created by ajlopez on 08/08/2016.
 */
public class TransactionPoolImpl implements TransactionPool {
    private static final Logger logger = LoggerFactory.getLogger("txpool");

    private final TransactionSet pendingTransactions;
    private final TransactionSet queuedTransactions;
    private final PendingAuthorizations pendingAuthorizations = new PendingAuthorizations();
    // pending txs admitted above the sender's own next nonce because pending tuples take the nonces below
    private final Set<Keccak256> admittedThroughTuples = new HashSet<>();
    // counts processBest calls, so a pending state handed out earlier can tell that a block came in since
    private long processedBlocks;

    private final Map<Keccak256, Long> transactionBlocks = new HashMap<>();
    private final Map<Keccak256, Long> transactionTimes = new HashMap<>();

    private final RskSystemProperties config;
    private final BlockStore blockStore;
    private final RepositoryLocator repositoryLocator;
    private final BlockFactory blockFactory;
    private final EthereumListener listener;
    private final TransactionExecutorFactory transactionExecutorFactory;
    private final SignatureCache signatureCache;
    private final int outdatedThreshold;
    private final int outdatedTimeout;

    private ScheduledExecutorService cleanerTimer;
    private ScheduledFuture<?> cleanerFuture;

    private ScheduledExecutorService accountTxRateLimitCleanerTimer;

    private Block bestBlock;

    private final TxPendingValidator validator;

    private final TxQuotaChecker quotaChecker;

    private final GasPriceTracker gasPriceTracker;

    @java.lang.SuppressWarnings("squid:S107")
    public TransactionPoolImpl(RskSystemProperties config, RepositoryLocator repositoryLocator, BlockStore blockStore, BlockFactory blockFactory, EthereumListener listener, TransactionExecutorFactory transactionExecutorFactory, SignatureCache signatureCache, int outdatedThreshold, int outdatedTimeout, TxQuotaChecker txQuotaChecker, GasPriceTracker gasPriceTracker) {
        this.config = config;
        this.blockStore = blockStore;
        this.repositoryLocator = repositoryLocator;
        this.blockFactory = blockFactory;
        this.listener = listener;
        this.transactionExecutorFactory = transactionExecutorFactory;
        this.signatureCache = signatureCache;
        this.outdatedThreshold = outdatedThreshold;
        this.outdatedTimeout = outdatedTimeout;
        this.quotaChecker = txQuotaChecker;
        this.gasPriceTracker = gasPriceTracker;

        pendingTransactions = new TransactionSet(this.signatureCache);
        queuedTransactions = new TransactionSet(this.signatureCache);

        this.validator = new TxPendingValidator(config.getNetworkConstants(), config.getActivationConfig(), config.getNumOfAccountSlots(), signatureCache);

        if (this.outdatedTimeout > 0) {
            this.cleanerTimer = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "TransactionPoolCleanerTimer"));
        }

        if (this.quotaChecker != null && this.config.isAccountTxRateLimitEnabled() && this.config.accountTxRateLimitCleanerPeriod() > 0) {
            this.accountTxRateLimitCleanerTimer = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "TxQuotaCleanerTimer"));
        }
    }

    @Override
    public void start() {
        processBest(blockStore.getBestBlock());

        if (this.outdatedTimeout > 0 && this.cleanerTimer != null) {
            this.cleanerFuture = this.cleanerTimer.scheduleAtFixedRate(this::cleanUp, this.outdatedTimeout, this.outdatedTimeout, TimeUnit.SECONDS);
        }

        if (this.accountTxRateLimitCleanerTimer != null) {
            this.accountTxRateLimitCleanerTimer.scheduleAtFixedRate(this.quotaChecker::cleanMaxQuotas, this.config.accountTxRateLimitCleanerPeriod(), this.config.accountTxRateLimitCleanerPeriod(), TimeUnit.MINUTES);
        }
    }

    @Override
    public void stop() {
        if (cleanerTimer != null) {
            cleanerTimer.shutdown();
        }

        if (accountTxRateLimitCleanerTimer != null) {
            accountTxRateLimitCleanerTimer.shutdown();
        }
    }

    public boolean hasCleanerFuture() {
        return this.cleanerFuture != null;
    }

    public void cleanUp() {
        final long timestampSeconds = this.getCurrentTimeInSeconds();
        this.removeObsoleteTransactions(timestampSeconds - this.outdatedTimeout);
    }

    public int getOutdatedThreshold() {
        return outdatedThreshold;
    }

    public int getOutdatedTimeout() {
        return outdatedTimeout;
    }

    public Block getBestBlock() {
        return bestBlock;
    }

    @Override
    public void setBestBlock(Block bestBlock) {
        this.bestBlock = bestBlock;
    }

    @Override
    public synchronized PendingState getPendingState() {
        RepositorySnapshot currentRepository = getCurrentRepository();
        removeObsoleteTransactions(this.outdatedThreshold, this.outdatedTimeout);
        return new BlockAwarePendingState(currentRepository, new TransactionSet(pendingTransactions, signatureCache), processedBlocks);
    }

    private PendingState getPendingState(RepositorySnapshot currentRepository) {
        removeObsoleteTransactions(this.outdatedThreshold, this.outdatedTimeout);
        return newPendingState(currentRepository, new TransactionSet(pendingTransactions, signatureCache));
    }

    private PendingState newPendingState(RepositorySnapshot repository, TransactionSet transactions) {
        return new PendingState(repository, transactions, pendingExecutorFactory(), signatureCache, this::pendingTupleNonces);
    }

    private PendingState.TransactionExecutorFactory pendingExecutorFactory() {
        return (executionRepository, tx) -> transactionExecutorFactory.newInstance(tx, 0, bestBlock.getCoinbase(), executionRepository, createFakePendingBlock(bestBlock), 0);
    }

    // called under the pool lock only
    private List<List<BigInteger>> pendingTupleNonces(RskAddress authority) {
        return pendingAuthorizations.tupleNonces(authority, pendingTransactions::hasTransactionWithHash);
    }

    private RepositorySnapshot getCurrentRepository() {
        return repositoryLocator.snapshotAt(getBestBlock().getHeader());
    }

    /**
     * Promotes the queued transactions that {@code tx} entering pending makes executable: its sender's successors,
     * then, for it and for each of them, the queued transactions of each RSKIP-545 authority from that authority's
     * pending nonce. One call tries at most {@code transaction.accountSlots} transactions in total and promotes at
     * most one set-code transaction through an authority, whose own authorities it does not visit. The others stay
     * queued. While a block is processed, no set-code transaction is promoted once that block has promoted one.
     */
    private List<Transaction> addSuccessors(Transaction tx, SetCodePromotions setCodePromotions) {
        List<Transaction> pendingTransactionsAdded = addSenderSuccessors(tx, setCodePromotions);

        List<Transaction> senderTransactions = new ArrayList<>(pendingTransactionsAdded);
        senderTransactions.add(0, tx);
        int attemptsLeft = config.getNumOfAccountSlots() - pendingTransactionsAdded.size();
        boolean isSetCodeAllowed = true;
        PendingState livePendingState = null;

        for (Transaction senderTransaction : senderTransactions) {
            for (RskAddress authority : new ArrayList<>(pendingAuthorizations.authoritiesOf(senderTransaction.getHash()))) {
                if (attemptsLeft <= 0) {
                    return pendingTransactionsAdded;
                }
                if (queuedTransactions.getTransactionsWithSender(authority).isEmpty()) {
                    continue;
                }
                if (livePendingState == null) {
                    // only nonces are read, from the live pending set, under the pool lock
                    livePendingState = newPendingState(getCurrentRepository(), pendingTransactions);
                }

                Optional<Transaction> found = queuedTransactionWithNonce(authority, livePendingState.getNonce(authority));
                while (found.isPresent() && attemptsLeft > 0 && (isSetCodeAllowed || !found.get().isType4()) && setCodePromotions.allows(found.get())) {
                    Transaction queued = found.get();
                    attemptsLeft--;
                    queuedTransactions.removeTransactionByHash(queued.getHash());

                    if (!this.internalAddTransaction(queued).pendingTransactionsWereAdded()) {
                        break;
                    }

                    isSetCodeAllowed = isSetCodeAllowed && !queued.isType4();
                    setCodePromotions.take(queued);
                    pendingTransactionsAdded.add(queued);
                    found = getQueuedSuccessor(queued);
                    if (!found.isPresent()) {
                        found = queuedTransactionWithNonce(authority, livePendingState.getNonce(authority));
                    }
                }
            }
        }

        return pendingTransactionsAdded;
    }

    private Optional<Transaction> queuedTransactionWithNonce(RskAddress account, BigInteger nonce) {
        return queuedTransactions.getTransactionsWithSender(account).stream()
                .filter(t -> t.getNonceAsInteger().equals(nonce))
                .findFirst();
    }

    private List<Transaction> addSenderSuccessors(Transaction tx, SetCodePromotions setCodePromotions) {
        List<Transaction> pendingTransactionsAdded = new ArrayList<>();
        Optional<Transaction> successor = this.getQueuedSuccessor(tx);

        while (successor.isPresent() && setCodePromotions.allows(successor.get())) {
            Transaction found = successor.get();
            queuedTransactions.removeTransactionByHash(found.getHash());

            if (!this.internalAddTransaction(found).pendingTransactionsWereAdded()) {
                break;
            }

            setCodePromotions.take(found);
            pendingTransactionsAdded.add(found);

            successor = this.getQueuedSuccessor(found);
        }

        return pendingTransactionsAdded;
    }

    private void emitEvents(List<Transaction> addedPendingTransactions) {
        if (listener != null && !addedPendingTransactions.isEmpty()) {
            EventDispatchThread.invokeLater(() -> {
                listener.onPendingTransactionsReceived(addedPendingTransactions);
                listener.onTransactionPoolChanged(TransactionPoolImpl.this);
            });
        }
    }

    @Override
    public synchronized List<Transaction> addTransactions(final List<Transaction> txs) {
        return addTransactions(txs, SetCodePromotions.unbounded());
    }

    private List<Transaction> addTransactions(List<Transaction> txs, SetCodePromotions setCodePromotions) {
        List<Transaction> pendingTransactionsAdded = new ArrayList<>();

        for (Transaction tx : txs) {
            TransactionPoolAddResult result = this.internalAddTransaction(tx);

            if (result.pendingTransactionsWereAdded()) {
                pendingTransactionsAdded.add(tx);
                pendingTransactionsAdded.addAll(this.addSuccessors(tx, setCodePromotions));
            }
        }

        this.emitEvents(pendingTransactionsAdded);

        return pendingTransactionsAdded;
    }

    private Optional<Transaction> getQueuedSuccessor(Transaction tx) {
        BigInteger next = tx.getNonceAsInteger().add(BigInteger.ONE);

        List<Transaction> txsaccount = this.queuedTransactions.getTransactionsWithSender(tx.getSender(signatureCache));

        if (txsaccount == null) {
            return Optional.empty();
        }

        return txsaccount.stream().filter(t -> t.getNonceAsInteger().equals(next)).findFirst();
    }

    private TransactionPoolAddResult internalAddTransaction(final Transaction tx) {
        if (pendingTransactions.hasTransaction(tx)) {
            return TransactionPoolAddResult.withError("pending transaction with same hash already exists");
        }

        if (queuedTransactions.hasTransaction(tx)) {
            return TransactionPoolAddResult.withError("queued transaction with same hash already exists");
        }

        RepositorySnapshot currentRepository = getCurrentRepository();
        TransactionValidationResult validationResult = shouldAcceptTx(tx, currentRepository);


        if (!validationResult.transactionIsValid()) {
            return TransactionPoolAddResult.withError(validationResult.getErrorMessage());
        }
        PendingState pendingState = getPendingState(currentRepository);

        Keccak256 hash = tx.getHash();
        logger.trace("add transaction {} {}", toBI(tx.getNonce()), tx.getHash());

        Optional<Transaction> replacedTx = pendingTransactions.getTransactionsWithSender(tx.getSender(signatureCache)).stream().filter(t -> t.getNonceAsInteger().equals(tx.getNonceAsInteger())).findFirst();

        Optional<TransactionPoolAddResult> delegatedAccountResult = rejectIfDelegatedAccountCannotBeAccepted
                (tx, tx.getSender(signatureCache), currentRepository, pendingState, replacedTx.isPresent());

        if (delegatedAccountResult.isPresent()) {
            return delegatedAccountResult.get();
        }

        if (replacedTx.isPresent() && !isBumpingGasPriceForSameNonceTx(tx, replacedTx.get())) {
            return TransactionPoolAddResult.withError("gas price not enough to bump transaction");
        }

        transactionBlocks.put(hash, getCurrentBestBlockNumber());

        final long timestampSeconds = this.getCurrentTimeInSeconds();
        transactionTimes.put(hash, timestampSeconds);

        BigInteger currentNonce = pendingState.getNonce(tx.getSender(signatureCache));
        BigInteger txNonce = tx.getNonceAsInteger();
        if (txNonce.compareTo(currentNonce) > 0) {
            this.addQueuedTransaction(tx);
            signatureCache.storeSender(tx);
            return TransactionPoolAddResult.okQueuedTransaction(tx);
        }

        if (this.config.isAccountTxRateLimitEnabled()) {
            TxQuotaChecker.CurrentContext currentContext = new TxQuotaChecker.CurrentContext(getBestBlock(), getPendingState(), getCurrentRepository(), this.gasPriceTracker);
            if (!this.quotaChecker.acceptTx(tx, replacedTx.orElse(null), currentContext)) {
                return TransactionPoolAddResult.withError("account exceeds quota");
            }
        }

        if (!senderCanPayPendingTransactionsAndNewTx(tx, currentRepository)) {
            // discard this tx to prevent spam
            return TransactionPoolAddResult.withError("insufficient funds to pay for pending and new transactions");
        }

        boolean replacesOneAdmittedThroughTuples = replacedTx.map(Transaction::getHash).filter(admittedThroughTuples::contains).isPresent();
        if (replacesOneAdmittedThroughTuples || txNonce.compareTo(ownNextNonce(tx.getSender(signatureCache), currentRepository)) > 0) {
            admittedThroughTuples.add(hash);
        }
        pendingAuthorizations.add(tx, tx.getSender(signatureCache));
        pendingTransactions.addTransaction(tx);
        signatureCache.storeSender(tx);

        return TransactionPoolAddResult.okPendingTransaction(tx);
    }

    @Override
    public synchronized TransactionPoolAddResult addTransaction(final Transaction tx) {
        TransactionPoolAddResult internalResult = this.internalAddTransaction(tx);
        List<Transaction> pendingTransactionsAdded = new ArrayList<>();

        if (!internalResult.transactionsWereAdded()) {
            return internalResult;
        } else if (internalResult.pendingTransactionsWereAdded()) {
            pendingTransactionsAdded.add(tx);
            pendingTransactionsAdded.addAll(this.addSuccessors(tx, SetCodePromotions.unbounded())); // addSuccessors only retrieves pending successors
        }

        this.emitEvents(pendingTransactionsAdded);

        return TransactionPoolAddResult.ok(internalResult.getQueuedTransactionsAdded(), pendingTransactionsAdded);
    }

    private boolean isBumpingGasPriceForSameNonceTx(Transaction newTx, Transaction oldTx) {
        //oldGasPrice * (100 + priceBump) / 100
        Coin oldGasPrice = oldTx.getGasPrice();
        Coin gasPriceBumped = oldGasPrice.multiply(BigInteger.valueOf(config.getGasPriceBump() + 100L)).divide(BigInteger.valueOf(100));

        return oldGasPrice.compareTo(newTx.getGasPrice()) < 0 && gasPriceBumped.compareTo(newTx.getGasPrice()) <= 0;
    }

    @Override
    public synchronized void processBest(Block newBlock) {
        processedBlocks++;
        SetCodePromotions setCodePromotions = SetCodePromotions.oneForThisBlock();
        logger.trace("Processing best block {} {}", newBlock.getNumber(), newBlock.getPrintableHash());

        BlockFork fork = getFork(this.bestBlock, newBlock);

        //we need to update the bestBlock before calling retractBlock
        //or else the transactions would be validated against outdated account state.
        this.setBestBlock(newBlock);

        // before retracting, so a retracted transaction is not refused because of an entry
        // the new state no longer allows. This also removes the pooled transactions mined in
        // the new blocks, since their nonces are now consumed, so acceptBlock usually finds
        // nothing left to remove.
        reconcileTransactionsWithStateNonce(setCodePromotions);

        if (fork != null) {
            for (Block blk : fork.getOldBlocks()) {
                retractBlock(blk, setCodePromotions);
            }

            for (Block blk : fork.getNewBlocks()) {
                acceptBlock(blk);
            }
        }

        removeObsoleteTransactions(this.outdatedThreshold, this.outdatedTimeout);

        pendingAuthorizations.removeNotPending(pendingTransactions::hasTransactionWithHash);

        if (listener != null) {
            EventDispatchThread.invokeLater(() -> listener.onTransactionPoolChanged(TransactionPoolImpl.this));
        }
    }

    private BlockFork getFork(Block oldBestBlock, Block newBestBlock) {
        if (oldBestBlock != null) {
            BlockchainBranchComparator branchComparator = new BlockchainBranchComparator(blockStore);
            return branchComparator.calculateFork(oldBestBlock, newBestBlock);
        } else {
            return null;
        }
    }

    @VisibleForTesting
    public void acceptBlock(Block block) {
        List<Transaction> txs = block.getTransactionsList();

        removeTransactions(txs);
    }

    @VisibleForTesting
    public void retractBlock(Block block) {
        retractBlock(block, SetCodePromotions.unbounded());
    }

    private void retractBlock(Block block, SetCodePromotions setCodePromotions) {
        List<Transaction> txs = block.getTransactionsList();

        logger.trace("Retracting block {} {} with {} txs", block.getNumber(), block.getPrintableHash(), txs.size());

        this.addTransactions(txs, setCodePromotions);
    }

    /**
     * Removes pending and queued transactions whose nonce is below the state nonce of their
     * sender at the current best block, since they can no longer be mined. For a delegated
     * sender, also removes any transaction above the state nonce, and moves a queued transaction
     * at the state nonce to pending, so the account keeps at most the one transaction that
     * executes next, as enforced when transactions are added, and the miner can include it.
     * Of the queued set-code transactions, at most one per block is moved; the others wait for later blocks.
     */
    private void reconcileTransactionsWithStateNonce(SetCodePromotions setCodePromotions) {
        List<Transaction> pooled = new ArrayList<>(pendingTransactions.getTransactions());
        pooled.addAll(queuedTransactions.getTransactions());

        if (pooled.isEmpty()) {
            return;
        }

        RepositorySnapshot repository = getCurrentRepository();
        Map<RskAddress, BigInteger> stateNonceBySender = new HashMap<>();
        Map<RskAddress, Boolean> isDelegatedBySender = new HashMap<>();
        Predicate<RskAddress> isDelegated = sender -> isDelegatedBySender.computeIfAbsent(
                sender, s -> isDelegatedAccount(repository, s));
        List<Keccak256> consumed = new ArrayList<>();
        List<Transaction> live = new ArrayList<>();
        for (Transaction tx : pooled) {
            BigInteger stateNonce = stateNonceBySender.computeIfAbsent(tx.getSender(signatureCache), repository::getNonce);
            if (tx.getNonceAsInteger().compareTo(stateNonce) < 0) {
                consumed.add(tx.getHash());
                logger.trace("Clear transaction with consumed nonce (mined or stale), nonce: [{}] state nonce: [{}] hash: [{}]", tx.getNonceAsInteger(), stateNonce, tx.getHash());
            } else {
                live.add(tx);
            }
        }
        // removed first, so a set-code tx whose nonce is used no longer counts its tuples below
        removeTransactionList(consumed);

        List<Keccak256> toRemove = new ArrayList<>();
        List<Transaction> toPromote = new ArrayList<>();

        for (Transaction tx : live) {
            RskAddress sender = tx.getSender(signatureCache);
            BigInteger stateNonce = stateNonceBySender.get(sender);

            int nonceComparison = tx.getNonceAsInteger().compareTo(stateNonce);

            if (nonceComparison > 0 && isDelegated.test(sender) && isAboveTheNonceTuplesReach(tx, stateNonce)) {
                toRemove.add(tx.getHash());
                logger.trace("Clear gapped transaction of delegated account, nonce: [{}] state nonce: [{}] hash: [{}]", tx.getNonceAsInteger(), stateNonce, tx.getHash());
            } else if (nonceComparison == 0 && queuedTransactions.hasTransaction(tx) && isDelegated.test(sender) && setCodePromotions.allows(tx)) {
                setCodePromotions.take(tx);
                toRemove.add(tx.getHash());
                toPromote.add(tx);
                logger.trace("Promote queued transaction of delegated account, nonce: [{}] hash: [{}]", tx.getNonceAsInteger(), tx.getHash());
            }
        }

        removeTransactionList(toRemove);

        promoteTransactions(toPromote, setCodePromotions);

        demoteTransactionsTuplesNoLongerReach(repository);
    }

    /**
     * A tx admitted through pending tuples becomes gapped if a set-code tx leaves pending without being mined. It and
     * the sender's later pending txs go back to queued, as a gapped tx on admission would, so they are not mined or
     * relayed as executable, and the sender's pending nonce falls back to the gap.
     */
    private void demoteTransactionsTuplesNoLongerReach(RepositorySnapshot repository) {
        // a demoted set-code tx stops counting its tuples, which can leave other senders' txs unreached
        while (demoteOnce(repository)) {
            logger.trace("Demoted txs pending tuples no longer reach; checking again");
        }
    }

    private boolean demoteOnce(RepositorySnapshot repository) {
        boolean demoted = false;
        admittedThroughTuples.removeIf(hash -> !pendingTransactions.hasTransactionWithHash(hash));
        Set<RskAddress> senders = new HashSet<>();
        for (Transaction tx : pendingTransactions.getTransactions()) {
            if (admittedThroughTuples.contains(tx.getHash())) {
                senders.add(tx.getSender(signatureCache));
            }
        }

        for (RskAddress sender : senders) {
            if (isDelegatedAccount(repository, sender)) {
                continue;
            }
            List<Transaction> ownPending = new ArrayList<>(pendingTransactions.getTransactionsWithSender(sender));
            Set<BigInteger> ownNonces = ownPending.stream().map(Transaction::getNonceAsInteger).collect(Collectors.toSet());
            BigInteger reached = PendingAuthorizations.nonceReached(repository.getNonce(sender), ownNonces, pendingTupleNonces(sender));

            for (Transaction tx : ownPending) {
                if (tx.getNonceAsInteger().compareTo(reached) > 0) {
                    pendingTransactions.removeTransactionByHash(tx.getHash());
                    admittedThroughTuples.remove(tx.getHash());
                    queuedTransactions.addTransaction(tx);
                    demoted = true;
                    logger.trace("Move back to queued a tx pending tuples no longer reach, nonce: [{}] hash: [{}]", tx.getNonceAsInteger(), tx.getHash());
                }
            }
        }
        return demoted;
    }

    // the sender's next nonce from its own pending txs only, as before RSKIP-545 tuples
    private BigInteger ownNextNonce(RskAddress sender, RepositorySnapshot repository) {
        BigInteger stateNonce = repository.getNonce(sender);
        return pendingTransactions.getTransactionsWithSender(sender).stream()
                .map(t -> t.getNonceAsInteger().add(BigInteger.ONE))
                .max(BigInteger::compareTo)
                .filter(nonce -> nonce.compareTo(stateNonce) >= 0)
                .orElse(stateNonce);
    }

    // RSKIP-545: pending tuples for the sender can take the nonces between its state nonce and this tx's nonce
    private boolean isAboveTheNonceTuplesReach(Transaction tx, BigInteger stateNonce) {
        BigInteger reached = PendingAuthorizations.nonceReached(stateNonce, Collections.emptySet(), pendingTupleNonces(tx.getSender(signatureCache)));
        return tx.getNonceAsInteger().compareTo(reached) > 0;
    }

    /**
     * Re-adds each transaction through the admission rules, so it lands in pending. A transaction
     * that no longer passes them is dropped, and the reason is logged.
     */
    private void promoteTransactions(List<Transaction> toPromote, SetCodePromotions setCodePromotions) {
        List<Transaction> pendingTransactionsAdded = new ArrayList<>();

        for (Transaction tx : toPromote) {
            TransactionPoolAddResult result = this.internalAddTransaction(tx);

            if (!result.transactionsWereAdded()) {
                logger.debug("Dropped queued transaction of delegated account on promotion, hash: [{}] reason: [{}]", tx.getHash(), result.getErrorMessage());
            } else if (result.pendingTransactionsWereAdded()) {
                pendingTransactionsAdded.add(tx);
                pendingTransactionsAdded.addAll(this.addSuccessors(tx, setCodePromotions));
            }
        }

        this.emitEvents(pendingTransactionsAdded);
    }

    private void removeObsoleteTransactions(int depth, int timeout) {
        this.removeObsoleteTransactions(this.getCurrentBestBlockNumber(), depth, timeout);
    }

    @VisibleForTesting
    public void removeObsoleteTransactions(long currentBlock, int depth, int timeout) {
        List<Keccak256> toremove = new ArrayList<>();
        final long timestampSeconds = this.getCurrentTimeInSeconds();

        for (Map.Entry<Keccak256, Long> entry : transactionBlocks.entrySet()) {
            long block = entry.getValue().longValue();

            if (block < currentBlock - depth) {
                toremove.add(entry.getKey());
                logger.trace("Clear outdated transaction, block.number: [{}] hash: [{}]", block, entry.getKey());
            }
        }

        removeTransactionList(toremove);

        if (timeout > 0) {
            this.removeObsoleteTransactions(timestampSeconds - timeout);
        }
    }

    @VisibleForTesting
    public synchronized void removeObsoleteTransactions(long timeSeconds) {
        List<Keccak256> toremove = new ArrayList<>();

        for (Map.Entry<Keccak256, Long> entry : transactionTimes.entrySet()) {
            long txtime = entry.getValue().longValue();

            if (txtime <= timeSeconds) {
                toremove.add(entry.getKey());
                logger.trace("Clear outdated transaction, hash: [{}]", entry.getKey());
            }
        }

        removeTransactionList(toremove);
    }

    private void removeTransactionList(List<Keccak256> toremove) {
        for (Keccak256 key : toremove) {
            pendingTransactions.removeTransactionByHash(key);
            queuedTransactions.removeTransactionByHash(key);

            transactionBlocks.remove(key);
            transactionTimes.remove(key);
        }
    }

    @Override
    public synchronized void removeTransactions(List<Transaction> txs) {
        for (Transaction tx : txs) {
            Keccak256 khash = tx.getHash();
            pendingTransactions.removeTransactionByHash(khash);
            queuedTransactions.removeTransactionByHash(khash);

            logger.trace("Clear transaction, hash: [{}]", khash);
        }
    }

    @Override
    public synchronized List<Transaction> getPendingTransactions() {
        removeObsoleteTransactions(this.outdatedThreshold, this.outdatedTimeout);
        return Collections.unmodifiableList(pendingTransactions.getTransactions());
    }

    @Override
    public synchronized List<Transaction> getQueuedTransactions() {
        removeObsoleteTransactions(this.outdatedThreshold, this.outdatedTimeout);
        List<Transaction> ret = new ArrayList<>();
        ret.addAll(queuedTransactions.getTransactions());
        return ret;
    }

    private void addQueuedTransaction(Transaction tx) {
        this.queuedTransactions.addTransaction(tx);
    }

    private long getCurrentTimeInSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private long getCurrentBestBlockNumber() {
        if (bestBlock == null) {
            return -1;
        }

        return bestBlock.getNumber();
    }

    private Block createFakePendingBlock(Block best) {
        // creating fake lightweight calculated block with no hashes calculations
        return blockFactory.newBlock(blockFactory.getBlockHeaderBuilder()
                                        .setParentHash(best.getHash().getBytes())
                                        .setDifficulty(best.getDifficulty())
                                        .setNumber(best.getNumber() + 1)
                                        .setGasLimit(ByteUtil.longToBytesNoLeadZeroes(Long.MAX_VALUE))
                                        .setTimestamp(best.getTimestamp() + 1)
                                        .build(),
                Collections.emptyList(), Collections.emptyList());
    }

    private TransactionValidationResult shouldAcceptTx(Transaction tx, RepositorySnapshot currentRepository) {
        return validator.isValid(tx, bestBlock, currentRepository.getAccountState(tx.getSender(signatureCache)));
    }

    /**
     * @param newTx             a transaction to be added to the pending list (nonce = last pending nonce + 1)
     * @param currentRepository
     * @return whether the sender balance is enough to pay for all pending transactions + newTx
     */
    private boolean senderCanPayPendingTransactionsAndNewTx(Transaction newTx, RepositorySnapshot currentRepository) {
        RskAddress sender = newTx.getSender(signatureCache);
        List<Transaction> transactions = pendingTransactions.getTransactionsWithSender(sender);
        BigInteger stateNonce = currentRepository.getNonce(sender);

        Coin accumTxCost = Coin.ZERO;
        for (Transaction t : transactions) {
            boolean isReplacedTx = t.getNonceAsInteger().equals(newTx.getNonceAsInteger());
            // a stale tx (nonce already consumed in state) can never be mined, so its cost can never be spent
            boolean isStaleTx = t.getNonceAsInteger().compareTo(stateNonce) < 0;
            // do not consider replaced or stale transactions for the calculations
            if (!isReplacedTx && !isStaleTx) {
                accumTxCost = accumTxCost.add(getTxBaseCost(t));
            }
        }

        Coin costWithNewTx = accumTxCost.add(getTxBaseCost(newTx));
        return costWithNewTx.compareTo(currentRepository.getBalance(sender)) <= 0;
    }

    private Coin getTxBaseCost(Transaction tx) {
        Coin gasCost = tx.getValue();
        if (bestBlock == null || getTransactionCost(tx, bestBlock.getNumber()) > 0) {
            BigInteger gasLimit = BigInteger.valueOf(GasCost.toGas(tx.getGasLimit()));
            gasCost = gasCost.add(tx.getGasPrice().multiply(gasLimit));
        }

        return gasCost;
    }

    private long getTransactionCost(Transaction tx, long number) {
        return tx.transactionCost(config.getNetworkConstants(), config.getActivationConfig().forBlock(number), signatureCache);
    }

    private Optional<TransactionPoolAddResult> rejectIfDelegatedAccountCannotBeAccepted(
            Transaction tx,
            RskAddress sender,
            RepositorySnapshot repository,
            PendingState pendingState,
            boolean isSameNonceReplacement
    ) {
        if (!isDelegatedAccount(repository, sender)) {
            return Optional.empty();
        }

        // EIP-7702 delegated accounts are intentionally limited to one transaction
        // in the pool. Same-nonce replacements are allowed to preserve the normal
        // replace-by-fee flow without increasing the number of occupied txpool slots.
        if (isSameNonceReplacement) {
            return Optional.empty();
        }

        // Stale entries (nonce already consumed in mined state, e.g. by a sponsor's
        // authorization tuple) can never be mined, so they must not occupy the slot.
        BigInteger stateNonce = repository.getNonce(sender);
        boolean alreadyHasTransaction = Stream.concat(
                        pendingTransactions.getTransactionsWithSender(sender).stream(),
                        queuedTransactions.getTransactionsWithSender(sender).stream())
                .anyMatch(t -> t.getNonceAsInteger().compareTo(stateNonce) >= 0);

        if (alreadyHasTransaction) {
            return Optional.of(TransactionPoolAddResult.withError("delegated account already has a transaction in the pool"));
        }

        BigInteger expectedNonce = pendingState.getNonce(sender);
        boolean hasNonceGap = tx.getNonceAsInteger().compareTo(expectedNonce) > 0;

        if (hasNonceGap) {
            return Optional.of(TransactionPoolAddResult.withError("gapped-nonce transaction from delegated account"));
        }
        return Optional.empty();
    }

    /**
     * Whether the pool limits {@code address} to one transaction as an EIP-7702 delegated account:
     * it carries the delegation authority flag and the delegation indicator as its code. Admission and
     * the reconciliation on each new best block both use this, so they agree on which accounts it covers.
     */
    private static boolean isDelegatedAccount(RepositorySnapshot repository, RskAddress address) {
        return repository.isActiveDelegatedEOA(address);
    }

    /**
     * While a block is processed, at most one queued set-code transaction is moved to pending, which bounds the
     * RSKIP-545 tuples recovered per block; the others stay queued for later blocks. Outside a block there is no bound.
     */
    private static final class SetCodePromotions {
        private final boolean isBounded;
        private boolean isTaken;

        private SetCodePromotions(boolean isBounded) {
            this.isBounded = isBounded;
        }

        static SetCodePromotions oneForThisBlock() {
            return new SetCodePromotions(true);
        }

        static SetCodePromotions unbounded() {
            return new SetCodePromotions(false);
        }

        boolean allows(Transaction queued) {
            return !(isBounded && isTaken && queued.isType4());
        }

        void take(Transaction promoted) {
            isTaken = isTaken || promoted.isType4();
        }
    }

    /**
     * The pending state handed out by {@link #getPendingState()}, read outside the pool lock. Its nonce is read under the
     * lock, and, if a block was processed since it was taken, from a fresh pending state, so the old state root is never
     * mixed with the pool's current transactions and tuples.
     */
    private final class BlockAwarePendingState extends PendingState {
        private final long takenAtBlock;

        private BlockAwarePendingState(RepositorySnapshot repository, TransactionSet transactions, long takenAtBlock) {
            super(repository, transactions, pendingExecutorFactory(), signatureCache, TransactionPoolImpl.this::pendingTupleNonces);
            this.takenAtBlock = takenAtBlock;
        }

        @Override
        public BigInteger getNonce(RskAddress addr) {
            synchronized (TransactionPoolImpl.this) {
                if (processedBlocks != takenAtBlock) {
                    return getPendingState(getCurrentRepository()).getNonce(addr);
                }
                return super.getNonce(addr);
            }
        }
    }
}
