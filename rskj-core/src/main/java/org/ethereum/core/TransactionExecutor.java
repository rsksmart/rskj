/*
 * This file is part of RskJ
 * Copyright (C) 2017 RSK Labs Ltd.
 * (derived from ethereumJ library, Copyright (c) 2016 <ether.camp>)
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
package org.ethereum.core;

import co.rsk.config.VmConfig;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.metrics.profilers.Metric;
import co.rsk.metrics.profilers.MetricKind;
import co.rsk.metrics.profilers.Profiler;
import co.rsk.metrics.profilers.ProfilerFactory;
import co.rsk.panic.PanicProcessor;
import co.rsk.rpc.modules.trace.ProgramSubtrace;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.db.BlockStore;
import org.ethereum.db.ReceiptStore;
import org.ethereum.vm.*;
import org.ethereum.vm.exception.VMException;
import org.ethereum.vm.program.Program;
import org.ethereum.vm.program.ProgramResult;
import org.ethereum.vm.program.invoke.ProgramInvoke;
import org.ethereum.vm.program.invoke.ProgramInvokeFactory;
import org.ethereum.vm.program.invoke.TransferInvoke;
import org.ethereum.vm.trace.ProgramTrace;
import org.ethereum.vm.trace.ProgramTraceProcessor;
import org.ethereum.vm.trace.SummarizedProgramTrace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import java.math.BigInteger;
import java.util.*;

import static co.rsk.util.ListArrayUtil.getLength;
import static co.rsk.util.ListArrayUtil.isEmpty;
import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP144;
import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP174;
import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP351;

import static org.ethereum.util.BIUtil.*;
import static org.ethereum.util.ByteUtil.EMPTY_BYTE_ARRAY;

/**
 * @author Roman Mandeleil
 * @since 19.12.2014
 */
public class TransactionExecutor {

    private static final Logger logger = LoggerFactory.getLogger("execute");
    private static final Profiler profiler = ProfilerFactory.getInstance();
    private static final PanicProcessor panicProcessor = new PanicProcessor();

    private final Constants constants;
    private final ActivationConfig.ForBlock activations;
    private final Transaction tx;
    private final int txindex;
    private final Repository track;
    private final Repository cacheTrack;
    private final BlockStore blockStore;
    private final ReceiptStore receiptStore;
    private final BlockFactory blockFactory;
    private final VmConfig vmConfig;
    private final PrecompiledContracts precompiledContracts;
    private final boolean enableRemasc;
    private String executionError = "";
    private final long gasConsumed;
    private Coin paidFees;

    private final ProgramInvokeFactory programInvokeFactory;
    private final RskAddress coinbase;

    private TransactionReceipt receipt;
    private ProgramResult result = new ProgramResult();
    private final Block executionBlock;

    private VM vm;
    private Program program;
    private List<ProgramSubtrace> subtraces;

    private PrecompiledContracts.PrecompiledContract precompiledContract;

    private long gasLeftover = 0;
    private long basicTxCost = 0;
    private long delegationResolutionCost = 0;
    private List<LogInfo> logs = null;
    private final Set<DataWord> deletedAccounts;
    private final SignatureCache signatureCache;
    private final long sublistGasLimit;

    private boolean localCall = false;

    private final Set<RskAddress> precompiledContractsCalled = new HashSet<>();

    private final boolean postponeFeePayment;

    private long authorizationRefund = 0;
    private boolean precompileExecutionFailed = false;

    public TransactionExecutor(
            Constants constants, ActivationConfig activationConfig, Transaction tx, int txindex, RskAddress coinbase,
            Repository track, BlockStore blockStore, ReceiptStore receiptStore, BlockFactory blockFactory,
            ProgramInvokeFactory programInvokeFactory, Block executionBlock, long gasConsumed, VmConfig vmConfig,
            boolean remascEnabled, PrecompiledContracts precompiledContracts, Set<DataWord> deletedAccounts,
            SignatureCache signatureCache, boolean postponeFeePayment, long sublistGasLimit) {
        this.constants = constants;
        this.signatureCache = signatureCache;
        this.activations = activationConfig.forBlock(executionBlock.getNumber());
        this.tx = tx;
        this.txindex = txindex;
        this.coinbase = coinbase;
        this.track = track;
        this.cacheTrack = track.startTracking();
        this.blockStore = blockStore;
        this.receiptStore = receiptStore;
        this.blockFactory = blockFactory;
        this.programInvokeFactory = programInvokeFactory;
        this.executionBlock = executionBlock;
        this.gasConsumed = gasConsumed;
        this.vmConfig = vmConfig;
        this.precompiledContracts = precompiledContracts;
        this.enableRemasc = remascEnabled;
        this.deletedAccounts = new HashSet<>(deletedAccounts);
        this.postponeFeePayment = postponeFeePayment;
        this.sublistGasLimit = sublistGasLimit;
    }

    /**
     * Validates and executes the transaction
     *
     * @return true if the transaction is valid and executed, false if the transaction is invalid
     */
    public boolean executeTransaction() {
        if (!this.init()) {
            return false;
        }

        this.execute();
        this.go();
        this.finalization();

        return true;
    }

    /**
     * Do all the basic validation, if the executor
     * will be ready to run the transaction at the end
     * set readyToExecute = true
     */
    private boolean init() {
        basicTxCost = tx.transactionCost(constants, activations, signatureCache);

        if (!transactionTypeIsValid()) {
            return false;
        }

        if (localCall) {
            return localCallGasIsValid();
        }


        long txGasLimit = GasCost.toGas(tx.getGasLimit());
        long gasLimit = (activations.isActive(RSKIP351) && activations.isActive(RSKIP144)) ? sublistGasLimit : GasCost.toGas(executionBlock.getGasLimit());

        if (!gasIsValid(txGasLimit, gasLimit)) {
            return false;
        }

        if (!nonceIsValid()) {
            return false;
        }

        Coin totalCost = tx.getValue();

        if (basicTxCost > 0 ) {
            Coin txGasCost = tx.getGasPrice().multiply(BigInteger.valueOf(txGasLimit));
            totalCost = totalCost.add(txGasCost);
        }

        Coin senderBalance = track.getBalance(tx.getSender(signatureCache));

        if (!isCovers(senderBalance, totalCost)) {

            logger.warn("Not enough cash: Require: {}, Sender cash: {}, tx {}", totalCost, senderBalance, tx.getHash());
            logger.warn("Transaction Data: {}", tx);
            logger.warn("Tx Included in the following block: {}", this.executionBlock);

            execError(String.format("Not enough cash: Require: %s, Sender cash: %s", totalCost, senderBalance));

            return false;
        }

        return transactionAddressesAreValid();
    }

    private boolean transactionTypeIsValid() {
        if (tx.isTypedTransactionNotAllowed(activations)) {
            logger.warn("Transaction type {} is not supported before its activation, tx {}", tx.getTypePrefix(), tx.getHash());
            execError("transaction type " + tx.getTypePrefix() + " is not supported before its activation");
            return false;
        }
        if(tx.isType4()){
            if(tx.isContractCreation()){
                logger.warn("Transaction type {} can not execute a contract, tx {}", tx.getTypePrefix(), tx.getHash());
                execError("transaction type " + tx.getTypePrefix() + " can not execute a contract");
                return false;
            }
            if (!hasSenderNoCodeOrActiveDelegation()) {
                logger.warn("Transaction type {} sender has non-delegated code, tx {}", tx.getTypePrefix(), tx.getHash());
                execError("transaction type " + tx.getTypePrefix() + " sender must be an EOA or an already-delegated account");
                return false;
            }

        }else{
            if (tx.isInitCodeSizeInvalidForTx(activations)) {
                String errorMessage = String.format("Initcode size for contract is invalid, it exceed the max limit size: initcode size = %d | maxAllowed = %d |  tx = %s", getLength(tx.getData()), Constants.getMaxInitCodeSize(), tx.getHash());
                logger.warn(errorMessage);
                execError(errorMessage);
                return false;
            }
        }
        return true;
    }

    private boolean localCallGasIsValid() {
        // eth_call / eth_estimateGas skip the block-level checks in init(), but the intrinsic-cost
        // check must still run: otherwise GasCost.subtract() throws later and leaks as -32603.
        // Read unsigned: GasCost.toGas throws for 8-byte limits of 2^63 or more, which eth_call can send
        BigInteger localCallGasLimit = new BigInteger(1, tx.getGasLimit());
        if (localCallGasLimit.compareTo(BigInteger.valueOf(basicTxCost)) < 0) {
            execError(String.format("Not enough gas for transaction execution: tx needs: %s tx sent: %s", basicTxCost, localCallGasLimit));
            return false;
        }
        return true;
    }

    private boolean hasSenderNoCodeOrActiveDelegation() {
        RskAddress sender = tx.getSender(signatureCache);
        byte[] code = track.getCode(sender);
        // RSKIP-545: accept a sender with no code (plain EOA or cleared delegation) or an active delegation.
        // Not isEOA: it requires isExist, and eth_call runs from addresses that have no state at all.
        return isEmpty(code) || track.isActiveDelegatedEOA(sender);
    }

    private boolean transactionAddressesAreValid() {
        // Prevent transactions with excessive address size
        byte[] receiveAddress = tx.getReceiveAddress().getBytes();
        if (receiveAddress != null && !Arrays.equals(receiveAddress, EMPTY_BYTE_ARRAY) && receiveAddress.length > Constants.getMaxAddressByteLength()) {
            logger.warn("Receiver address to long: size: {}, tx {}", receiveAddress.length, tx.getHash());
            logger.warn("Transaction Data: {}", tx);
            logger.warn("Tx Included in the following block: {}", this.executionBlock);

            return false;
        }

        if (!tx.acceptTransactionSignature(constants.getChainId())) {
            logger.warn("Transaction {} signature not accepted: {}", tx.getHash(), tx.getSignature());
            logger.warn("Transaction Data: {}", tx);
            logger.warn("Tx Included in the following block: {}", this.executionBlock);

            panicProcessor.panic("invalidsignature",
                    String.format("Transaction %s signature not accepted: %s",
                            tx.getHash(), tx.getSignature()));
            execError(String.format("Transaction signature not accepted: %s", tx.getSignature()));

            return false;
        }

        return true;
    }

    private boolean nonceIsValid() {
        BigInteger reqNonce = track.getNonce(tx.getSender(signatureCache));
        BigInteger txNonce = toBI(tx.getNonce());

        if (isNotEqual(reqNonce, txNonce)) {
            if (logger.isWarnEnabled()) {
                logger.warn("Invalid nonce: sender {}, required: {} , tx.nonce: {}, tx {}", tx.getSender(signatureCache), reqNonce, txNonce, tx.getHash());
                logger.warn("Transaction Data: {}", tx);
                logger.warn("Tx Included in the following block: {}", this.executionBlock.getShortDescr());
            }

            execError(String.format("Invalid nonce: required: %s , tx.nonce: %s", reqNonce, txNonce));
            return false;
        }

        return true;
    }

    private boolean gasIsValid(long txGasLimit, long curContainerGasLimit) {
        // if we've passed the curContainerGasLimit limit we must stop exec
        // cumulativeGas being equal to GasCost.MAX_GAS is a border condition
        // which is used on some stress tests, but its far from being practical
        // as the current gas limit on blocks is 6.8M... several orders of magnitude
        // less than the theoretical max gas on blocks.
        long cumulativeGas = GasCost.add(txGasLimit, gasConsumed);

        boolean cumulativeGasReached = cumulativeGas > curContainerGasLimit || cumulativeGas == GasCost.MAX_GAS;
        if (cumulativeGasReached) {
            execError(String.format("Too much gas used in this block or sublist(RSKIP144): available in sublist: %s tx sent: %s",
                    curContainerGasLimit - txGasLimit,
                    txGasLimit));
            return false;
        }

        if (txGasLimit < basicTxCost) {
            execError(String.format("Not enough gas for transaction execution: tx needs: %s tx sent: %s", basicTxCost, txGasLimit));
            return false;
        }

        return true;
    }

    private void execute() {
        logger.trace("Execute transaction {} {}", toBI(tx.getNonce()), tx.getHash());

        track.increaseNonce(tx.getSender(signatureCache));

        if (!localCall) {
            long txGasLimit = GasCost.toGas(tx.getGasLimit());
            Coin gasPrice = effectiveGasPrice();
            Coin txGasCost = gasPrice.multiply(BigInteger.valueOf(txGasLimit));
            track.addBalance(tx.getSender(signatureCache), txGasCost.negate());

            logger.trace("Paying: txGasCost: [{}], gasPrice: [{}], gasLimit: [{}]", txGasCost, gasPrice, txGasLimit);
        }

        if(tx.isType4()){
            authorizationRefund = processAuthorizationList(tx.getAuthorizationList(), track, tx);
            call();
        }else{
            if (tx.isContractCreation()) {
                create();
            } else {
                call();
            }
        }
    }

    private long processAuthorizationList(List<SetCodeAuthorization> authorizationList, Repository repository, Transaction tx) {
        SetCodeAuthorizationTransactionExecutor authorizationTransactionExecutor = new SetCodeAuthorizationTransactionExecutor();
        BigInteger outerTransactionChainId = BigInteger.valueOf(Byte.toUnsignedInt(tx.getChainId()));
        long totalRefund = 0;

        for (SetCodeAuthorization authorization : authorizationList) {
            Repository authorizationTrack = repository.startTracking();
            try {
                long refund = authorizationTransactionExecutor.processAuthorizationTuple(authorizationTrack, outerTransactionChainId, authorization);
                totalRefund = Math.addExact(totalRefund, refund);
                authorizationTrack.commit();
            } catch (Exception e) {
                authorizationTrack.rollback();
                logger.debug("Authorization processing failed. tx={}", tx.getHash(), e);
            }
        }
        return totalRefund;
    }

    private boolean enoughGas(long txGasLimit, long requiredGas, long gasUsed) {
        if (!activations.isActive(ConsensusRule.RSKIP136)) {
            return txGasLimit >= requiredGas;
        }
        return txGasLimit >= gasUsed;
    }

    private void call() {
        logger.trace("Call transaction {} {}", toBI(tx.getNonce()), tx.getHash());

        RskAddress targetAddress = tx.getReceiveAddress();

        // DataWord(targetAddress)) can fail with exception:
        // java.lang.RuntimeException: Data word can't exceed 32 bytes:
        // if targetAddress size is greater than 32 bytes.
        // But init() will detect this earlier
        precompiledContract = precompiledContracts.getContractForAddress(activations, DataWord.valueOf(targetAddress.getBytes()));

        this.subtraces = new ArrayList<>();

        if (precompiledContract != null) {
            this.precompiledContractsCalled.add(targetAddress);
            Metric metric = profiler.start(MetricKind.PRECOMPILED_CONTRACT_INIT);
            PrecompiledContractArgs args = PrecompiledContractArgsBuilder.builder()
                    .transaction(tx)
                    .executionBlock(executionBlock)
                    .repository(cacheTrack)
                    .blockStore(blockStore)
                    .receiptStore(receiptStore)
                    .logs(result.getLogInfoList())
                    .build();

            precompiledContract.init(args);

            profiler.stop(metric);
            metric = profiler.start(MetricKind.PRECOMPILED_CONTRACT_EXECUTE);

            long requiredGas = precompiledContract.getGasForData(tx.getData());
            long txGasLimit = GasCost.toGas(tx.getGasLimit());
            long gasUsed = GasCost.add(requiredGas, basicTxCost);
            if (!enoughGas(txGasLimit, requiredGas, gasUsed)) {
                // no refund no endowment
                execError(String.format( "Out of Gas calling precompiled contract at block %d " +
                                "for address 0x%s. required: %s, used: %s, left: %s ",
                        executionBlock.getNumber(), targetAddress.toString(), requiredGas, gasUsed, gasLeftover));
                gasLeftover = 0;
                if (localCall) {
                    // A simulated call reports the failure through its result, as a failing precompiled contract does
                    result.setException(new Program.OutOfGasException("%s", executionError));
                } else if (activations.isActive(ConsensusRule.RSKIP692)) {
                    // An exceptional halt consumes the gas limit, so the refunds that survive a halt apply to it
                    result.spendGas(txGasLimit);
                }
                profiler.stop(metric);
                return;
            }

            gasLeftover = activations.isActive(ConsensusRule.RSKIP136) ?
                    GasCost.subtract(txGasLimit, gasUsed) :
                    txGasLimit - gasUsed;

            // FIXME: save return for vm trace
            try {
                byte[] out = precompiledContract.execute(tx.getData());
                this.subtraces = precompiledContract.getSubtraces();
                result.setHReturn(out);
                if (!track.isExist(targetAddress)) {
                    track.createAccount(targetAddress);
                    track.initializeStorage(targetAddress);
                } else if (!track.hasInitializedStorage(targetAddress)) {
                    track.initializeStorage(targetAddress);
                }
            } catch (VMException | RuntimeException e) {
                precompileExecutionFailed = true;
                if (!localCall && activations.isActive(ConsensusRule.RSKIP692)) {
                    gasLeftover = 0;
                    gasUsed = txGasLimit;
                    // Discard what the precompiled contract did before failing. The nonce increase, the fee
                    // and the authorization list were applied on track, so they are not rolled back.
                    // A precompiled contract cannot add internal transactions to the result, and its
                    // subtraces are only read on success, so there are none to reject.
                    result.clearFieldsOnException();
                    cacheTrack.rollback();
                    execError(e);
                }
                result.setException(e);
            }
            result.spendGas(gasUsed);
            profiler.stop(metric);
        } else {

            DelegationCodeResolver.ExecutionCode executionCode = DelegationCodeResolver.resolveExecutionCode(track, targetAddress, this::isPrecompile, this.activations);

            delegationResolutionCost = executionCode.isDelegationFollowed() ? GasCost.DELEGATION_RESOLUTION_COST : 0;

            long txGasLimit = GasCost.toGas(tx.getGasLimit());
            long gasUsed = GasCost.add(basicTxCost, delegationResolutionCost);

            if (txGasLimit < gasUsed) {
                execError(String.format("Not enough gas to resolve the delegated destination: tx needs: %s tx sent: %s", gasUsed, txGasLimit));
                gasLeftover = 0;
                result.spendGas(txGasLimit);
                result.setException(new Program.OutOfGasException("%s", executionError));
                return;
            }

            byte[] code = executionCode.getCode();
            // Code is never null; empty array means no executable code
            if (isEmpty(code)) {
                gasLeftover = GasCost.subtract(txGasLimit, gasUsed);
                result.spendGas(gasUsed);
            } else {
                createProgram(code, cacheTrack);
            }
        }

        if (result.getException() == null) {
            Coin endowment = tx.getValue();
            cacheTrack.transfer(tx.getSender(signatureCache), targetAddress, endowment);
        }
    }

    private void create() {
        RskAddress newContractAddress = tx.getContractAddress();
        cacheTrack.createAccount(newContractAddress, activations.isActive(RSKIP174) && cacheTrack.isExist(newContractAddress));

        if (isEmpty(tx.getData())) {
            gasLeftover = GasCost.subtract(GasCost.toGas(tx.getGasLimit()), basicTxCost);
            // If there is no data, then the account is created, but without code nor
            // storage. It doesn't even call initializeStorage() to setup a storage root
        } else {
            cacheTrack.initializeStorage(newContractAddress);
            ProgramInvoke programInvoke = programInvokeFactory.createProgramInvoke(tx, txindex, executionBlock, cacheTrack, blockStore, signatureCache);

            this.vm = new VM(vmConfig, precompiledContracts);
            this.program = new Program(vmConfig, precompiledContracts, blockFactory, activations, tx.getData(), programInvoke, tx, deletedAccounts, signatureCache);

            // reset storage if the contract with the same address already exists
            // TCK test case only - normally this is near-impossible situation in the real network
            /* Storage keys not available anymore in a fast way
            ContractDetails contractDetails = program.getStorage().getContractDetails(newContractAddress);
            for (DataWord key : contractDetails.getStorageKeys()) {
                program.storageSave(key, DataWord.ZERO);
            }
            */
        }

        Coin endowment = tx.getValue();
        cacheTrack.transfer(tx.getSender(signatureCache), newContractAddress, endowment);
    }

    private void execError(Throwable err) {
        logger.error("execError: ", err);
        String message = err.getMessage();
        executionError = message != null && !message.isEmpty() ? message : err.getClass().getSimpleName();
    }

    private void execError(String err) {
        logger.trace(err);
        executionError = err;
    }

    private void go() {
        // TODO: transaction call for pre-compiled  contracts
        if (vm == null) {
            cacheTrack.commit();
            return;
        }

        logger.trace("Go transaction {} {}", toBI(tx.getNonce()), tx.getHash());

        //Set the deleted accounts in the block in the remote case there is a CREATE2 creating a deleted account

        Metric metric = profiler.start(MetricKind.VM_EXECUTE);
        try {

            // Charge basic cost of the transaction
            program.spendGas(basicTxCost, "TRANSACTION COST");
            program.spendGas(delegationResolutionCost, "DELEGATION RESOLUTION");
            vm.play(program);

            // This line checks whether the invoked smart contract calls a Precompiled contract.
            // This flag is then taken by the Parallel transaction handler, if the tx calls a precompiled contract,
            // it should be executed sequentially.
            this.precompiledContractsCalled.addAll(program.precompiledContractsCalled());

            result = program.getResult();
            gasLeftover = GasCost.subtract(GasCost.toGas(tx.getGasLimit()), program.getResult().getGasUsed());

            if (tx.isContractCreation() && !result.isRevert()) {
                createContract();
            }

            if (result.getException() != null || result.isRevert()) {
                result.clearFieldsOnException();
                cacheTrack.rollback();

                if (result.getException() != null) {
                    throw result.getException();
                } else {
                    execError("REVERT opcode executed");
                }
            }
        } catch (Exception e) {
            cacheTrack.rollback();
            gasLeftover = 0;
            execError(e);
            result.setException(e);
            profiler.stop(metric);
            return;
        }
        cacheTrack.commit();
        profiler.stop(metric);
    }

    private void createContract() {
        // Recorded first so every path records it. The early returns below set an exception on the program,
        // so the caller clears the result's fields (clearFieldsOnException) and rolls back.
        result.addCreatedAccount(DataWord.valueOf(tx.getContractAddress().getBytes()));

        byte[] code = program.getResult().getHReturn();
        int codeSize = getLength(code);
        long storageCost = GasCost.multiply(GasCost.CREATE_DATA, codeSize);

        if (hasInvalidCodePrefix(code, codeSize)) {
            return;
        }

        if (hasInsufficientGasForStorage(storageCost)) {
            return;
        }

        if (exceedsMaxContractSize(codeSize)) {
            return;
        }

        // Save contract code
        gasLeftover = GasCost.subtract(gasLeftover, storageCost);
        program.spendGas(storageCost, "CONTRACT DATA COST");
        cacheTrack.saveCode(tx.getContractAddress(), code);
    }

    private boolean hasInsufficientGasForStorage(long storageCost) {
        if (gasLeftover < storageCost) {
            configureRuntimeExceptionOnProgram(
                    Program.ExceptionHelper.notEnoughSpendingGas(
                            program,
                            "No gas to return just created contract",
                            storageCost));
            return true;
        }
        return false;
    }

    private boolean exceedsMaxContractSize(int codeSize) {
        if (codeSize > Constants.getMaxContractSize()) {
            configureRuntimeExceptionOnProgram(
                    Program.ExceptionHelper.tooLargeContractSize(
                            program,
                            Constants.getMaxContractSize(),
                            codeSize));
            return true;
        }
        return false;
    }

    private boolean hasInvalidCodePrefix(byte[] code, int codeSize) {
        if (activations.isActive(ConsensusRule.RSKIP544) && codeSize > 0 && code[0] == (byte) 0xEF) {
            logger.info("Contract creation rejected: code starts with 0xEF (RSKIP544), contract: [{}], tx: [{}]",
                    tx.getContractAddress(), tx.getHash());
            configureRuntimeExceptionOnProgram(
                    Program.ExceptionHelper.invalidCodePrefix(program));
            return true;
        }
        return false;
    }

    private void configureRuntimeExceptionOnProgram(RuntimeException e) {
        program.setRuntimeFailure(e);
        result = program.getResult();
        result.setHReturn(EMPTY_BYTE_ARRAY);
    }

    public TransactionReceipt getReceipt() {
        if (receipt == null) {
            receipt = new TransactionReceipt();
            long totalGasUsed = GasCost.add(gasConsumed, getGasConsumed());
            receipt.setCumulativeGas(totalGasUsed);
            receipt.setTransaction(tx);
            receipt.setLogInfoList(getVMLogs());
            receipt.setGasUsed(getGasConsumed());
            receipt.setStatus(executionError.isEmpty() ? TransactionReceipt.SUCCESS_STATUS : TransactionReceipt.FAILED_STATUS);
        }
        return receipt;
    }

    private void finalization() {
        // RSK if local call gas balances must not be changed
        if (localCall) {
            // there's no need to save any change
            localCallFinalization();
            return;
        }

        logger.trace("Finalize transaction {} {}", toBI(tx.getNonce()), tx.getHash());

        cacheTrack.commit();

        //Transaction sender is stored in cache
        signatureCache.storeSender(tx);

        refundGas();

        Coin refund = calculateRefund();
        Coin fee = calculateFee();

        // Refund unused/refunded gas to sender
        RskAddress txSender = tx.getSender(signatureCache);
        track.addBalance(txSender, refund);
        logger.trace("Pay total refund to sender: [{}], refund val: [{}]", txSender, refund);

        //TODO: REMOVE THIS WHEN THE LocalBLockTests starts working with REMASC
        if (!postponeFeePayment) {
            if (enableRemasc) {
                logger.trace("Adding fee to remasc contract account");
                track.addBalance(PrecompiledContracts.REMASC_ADDR, fee);
            } else {
                track.addBalance(coinbase, fee);
            }
        }

        this.paidFees = fee;

        logger.trace("Processing result");
        // Should include only LogInfo's that was added during not rejected transactions
        logs =  result.logsFromNonRejectedTransactions();

        result.getCodeChanges().forEach((key, value) -> track.saveCode(new RskAddress(key), value));
        // Traverse list of suicides
        result.getDeleteAccounts().forEach(address -> processMarkedAccount(new RskAddress(address)));

        track.clearTransientStorage();

        logger.trace("tx listener done");

        logger.trace("tx finalization done");
    }

    private void processMarkedAccount(RskAddress address) {
        if (isDeletedBySelfdestruct(address)) {
            track.delete(address);
        } else {
            track.clearAccount(address);
        }
    }

    /**
     * RSKIP701: an account marked by SELFDESTRUCT is deleted when the RSKIP is not active, when it was created in
     * this transaction or when its nonce is zero. Otherwise it is cleared instead: code, storage and balance are
     * removed and the account node keeps its nonce.
     */
    private boolean isDeletedBySelfdestruct(RskAddress address) {
        return !activations.isActive(ConsensusRule.RSKIP701)
                || isCreatedInTransaction(address)
                || track.getNonce(address).signum() == 0;
    }

    private boolean isCreatedInTransaction(RskAddress address) {
        return result.getCreatedAccounts().contains(DataWord.valueOf(address.getBytes()));
    }

    private void localCallFinalization() {
        if(result == null) {
            logger.warn("this is unexpected, a transaction executor should always have a non null result");
            return;
        }

        if(result.getException() != null) {
            logger.warn("Local call produced an execution error: {}", executionError != null ? executionError : "unexpected");
            return;
        }

        logger.trace("Finalize transaction gas estimation, txHash: {}, nonce:{},", tx.getHash(), toBI(tx.getNonce()));

        refundGas();
        result.setGasUsed(getGasConsumed());

        if (logger.isTraceEnabled()) {
            logger.trace("Pay total refund to sender: [{}], refund val: [{}]", tx.getSender(signatureCache), calculateRefund());
        }

        this.paidFees = calculateFee();   // Transfer fees to miner

        logger.trace("Processing result for gas estimation");

        logs =  result.logsFromNonRejectedTransactions();

        logger.trace("tx listener for gas estimation done");
        logger.trace("tx finalization for gas estimation done");
    }

    /**
     * Before RSKIP692 a failing direct call to a precompiled contract is charged the full gas limit even though
     * gasLeftover is not zero. Every other outcome is charged by gasLeftover. After an EVM exceptional halt
     * gasLeftover holds only the capped authorization refund, because the halt clears the future refund and the
     * deleted accounts, so a transaction without an authorization list is still charged the full gas limit.
     */
    private boolean chargesFullGasLimit() {
        return precompileExecutionFailed && !activations.isActive(ConsensusRule.RSKIP692);
    }

    // The price the transaction pays per unit of gas in the block being executed
    private Coin effectiveGasPrice() {
        return tx.effectiveGasPrice(executionBlock.getMinimumGasPrice());
    }

    private Coin calculateFee() {
        if (chargesFullGasLimit()) {
            return effectiveGasPrice().multiply(toBI(tx.getGasLimit()));
        }
        BigInteger chargedGas = toBI(tx.getGasLimit()).subtract(BigInteger.valueOf(gasLeftover));
        return effectiveGasPrice().multiply(chargedGas);
    }

    private Coin calculateRefund() {
        if (chargesFullGasLimit()) {
            return Coin.ZERO;
        }
        return effectiveGasPrice().multiply(BigInteger.valueOf(gasLeftover));
    }

    private void refundGas() {
        // Accumulate refunds for deleted accounts and authorizations before applying the refund cap
        result.addFutureRefund(GasCost.multiply(result.getDeleteAccounts().size(), GasCost.SUICIDE_REFUND));
        result.addFutureRefund(authorizationRefund);

        // The actual refund is capped to half of the gas used
        long gasRefund = Math.min(result.getFutureRefund(), result.getGasUsed() / 2);

        result.addDeductedRefund(gasRefund);
        result.setGasUsedBeforeRefunds(result.getGasUsed());

        gasLeftover = activations.isActive(ConsensusRule.RSKIP136) ? GasCost.add(gasLeftover, gasRefund) : gasLeftover + gasRefund;
    }


    /**
     * This extracts the trace to an object in memory.
     * Refer to {@link org.ethereum.vm.VMUtils#saveProgramTraceFile} for a way to saving the trace to a file.
     */
    public void extractTrace(ProgramTraceProcessor programTraceProcessor) {
        if (program != null) {
            // TODO improve this settings; the trace should already have the values
            ProgramTrace trace = program.getTrace().result(result.getHReturn()).error(result.getException()).revert(result.isRevert());
            programTraceProcessor.processProgramTrace(trace, tx.getHash());
        }
        else {
            TransferInvoke invoke = new TransferInvoke(DataWord.valueOf(tx.getSender(signatureCache).getBytes()), DataWord.valueOf(tx.getReceiveAddress().getBytes()), 0L, DataWord.valueOf(tx.getValue().getBytes()), tx.getData());

            SummarizedProgramTrace trace = new SummarizedProgramTrace(invoke);

            if (this.subtraces != null) {
                for (ProgramSubtrace subtrace : this.subtraces) {
                    trace.addSubTrace(subtrace);
                }
            }

            // A failed transaction must not trace as a success. These failed with no program: a precompiled
            // contract out of gas or throwing (RSKIP-692), and a delegation resolution that could not be paid.
            if (!executionError.isEmpty()) {
                Exception error = result.getException() != null ? result.getException() : new Program.OutOfGasException("%s", executionError);
                trace.error(error);
            }

            programTraceProcessor.processProgramTrace(trace, tx.getHash());
        }
    }

    public TransactionExecutor setLocalCall(boolean localCall) {
        this.localCall = localCall;
        this.tx.setLocalCallTransaction(localCall);
        return this;
    }

    public List<LogInfo> getVMLogs() {
        return logs;
    }

    public ProgramResult getResult() {
        return result;
    }

    public String getExecutionError() {
        return executionError;
    }

    public long getGasConsumed() {
        if (activations.isActive(ConsensusRule.RSKIP136)) {
            return GasCost.subtract(GasCost.toGas(tx.getGasLimit()), gasLeftover);
        }
        return toBI(tx.getGasLimit()).subtract(toBI(gasLeftover)).longValue();
    }

    public Coin getPaidFees() { return paidFees; }

    @Nonnull
    public Set<RskAddress> precompiledContractsCalled() {
        return this.precompiledContractsCalled.isEmpty() ? Collections.emptySet() : new HashSet<>(this.precompiledContractsCalled);
    }

    private boolean isPrecompile(RskAddress address) {
        return precompiledContracts.getContractForAddress(activations, DataWord.valueOf(address.getBytes())) != null;
    }

    private void createProgram(byte[] code, Repository cacheTrack) {
        ProgramInvoke programInvoke = programInvokeFactory.createProgramInvoke(
                tx,
                txindex,
                executionBlock,
                cacheTrack,
                blockStore,
                signatureCache
        );

        this.vm = new VM(vmConfig, precompiledContracts);

        this.program = new Program(
                vmConfig,
                precompiledContracts,
                blockFactory,
                activations,
                code,
                programInvoke,
                tx,
                deletedAccounts,
                signatureCache
        );
    }
}
