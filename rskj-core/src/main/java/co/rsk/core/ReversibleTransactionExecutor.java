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
package co.rsk.core;

import co.rsk.core.exception.TransactionExecutionRejectedException;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import org.ethereum.core.Block;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionBuilder;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;
import org.ethereum.crypto.ECKey;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.ProgramResult;

import java.math.BigInteger;
import java.util.List;

/**
 * Encapsulates the logic to execute a transaction in an
 * isolated environment (e.g. no persistent state changes).
 */
public class ReversibleTransactionExecutor {

    private final RepositoryLocator repositoryLocator;
    private final TransactionExecutorFactory transactionExecutorFactory;
    private final PrecompiledContracts precompiledContracts;

    public ReversibleTransactionExecutor(RepositoryLocator repositoryLocator, TransactionExecutorFactory transactionExecutorFactory, PrecompiledContracts precompiledContracts) {
        this.repositoryLocator = repositoryLocator;
        this.transactionExecutorFactory = transactionExecutorFactory;
        this.precompiledContracts = precompiledContracts;
    }

    /**
     * Estimates gas against the provided snapshot using the executor's
     * configured precompiled contracts. The simulated transaction is not marked as a local call,
     * so native contracts treat it as the real transaction it estimates.
     */
    public TransactionExecutor estimateGas(Block executionBlock, RskAddress coinbase, RepositorySnapshot snapshot,
                                           ReversibleTransactionParams params) {
        Repository track = snapshot.startTracking();
        ReversibleTransaction tx = newReversibleTransaction(track, params);
        TransactionExecutor executor = newLocalExecutor(tx, track, executionBlock, coinbase, precompiledContracts);
        // setLocalCall also marks the transaction as a local call, which native contracts read to tell a local
        // call apart. A gas estimate simulates the transaction as it would be sent, so that mark is removed.
        tx.setLocalCallTransaction(false);
        return execute(executor);
    }

    public ProgramResult executeTransactionAtBlock(
            Block executionBlock,
            RskAddress coinbase,
            ReversibleTransactionParams params) {
        RepositorySnapshot snapshot = repositoryLocator.snapshotAt(executionBlock.getHeader());
        return executeTransactionOnSnapshot(snapshot, executionBlock, coinbase, precompiledContracts, params);
    }

    public ProgramResult executeTransactionOnSnapshot(
            RepositorySnapshot snapshot,
            Block executionBlock,
            RskAddress coinbase,
            PrecompiledContracts precompiledContracts,
            ReversibleTransactionParams params) {
        Repository track = snapshot.startTracking();
        ReversibleTransaction tx = newReversibleTransaction(track, params);
        return execute(newLocalExecutor(tx, track, executionBlock, coinbase, precompiledContracts)).getResult();
    }

    @SuppressWarnings("java:S6218")
    public record ReversibleTransactionParams(
            byte[] gasPrice,
            byte[] gasLimit,
            byte[] toAddress,
            byte[] value,
            byte[] data,
            RskAddress fromAddress,
            List<SetCodeAuthorization> authorizationList,
            byte chainId,
            TransactionType type,
            byte[] accessListBytes,
            byte[] maxPriorityFeePerGas,
            byte[] maxFeePerGas
    ) {}

    private static ReversibleTransaction newReversibleTransaction(Repository track, ReversibleTransactionParams params) {
        return new ReversibleTransaction(CommonParsingUtils.unsignedBytes(track.getNonce(params.fromAddress())), params);
    }

    private TransactionExecutor newLocalExecutor(ReversibleTransaction tx, Repository track, Block executionBlock,
                                                 RskAddress coinbase, PrecompiledContracts precompiledContracts) {
        return transactionExecutorFactory
                .newInstance(tx, 0, coinbase, track, executionBlock, 0, precompiledContracts)
                .setLocalCall(true);
    }

    private static TransactionExecutor execute(TransactionExecutor executor) {
        if (!executor.executeTransaction()) {
            throw new TransactionExecutionRejectedException(executor.getExecutionError());
        }

        return executor;
    }

    private static class ReversibleTransaction extends Transaction {

        /**
         * A fixed public-only key returned by {@link #getKey()}: the generator point G, which is the public key of
         * private key 1. A simulated peg-out therefore logs this key's BTC address, not the sender's.
         */
        private static final ECKey PLACEHOLDER_KEY = ECKey.fromPublicOnly(ECKey.CURVE.getG());

        private static final long MAX_LOCAL_CALL_GAS_LIMIT = Long.MAX_VALUE;

        private ReversibleTransaction(byte[] nonce, ReversibleTransactionParams params) {
            this(buildReversibleTransaction(nonce, params), params.fromAddress());
        }

        private ReversibleTransaction(Transaction transaction, RskAddress fromAddress) {
            super(
                    transaction.getNonce(),
                    transaction.getGasPrice(),
                    transaction.getGasLimit(),
                    transaction.getReceiveAddress(),
                    transaction.getValue(),
                    transaction.getData(),
                    transaction.getChainId(),
                    transaction.isLocalCallTransaction(),
                    transaction.getTypePrefix(),
                    transaction.getAccessListBytes(),
                    transaction.getMaxPriorityFeePerGas(),
                    transaction.getMaxFeePerGas(),
                    transaction.getAuthorizationList()
            );
            this.sender = fromAddress;
        }

        /**
         * We don't call Transaction.fromCallArguments(...) directly because it would
         * reject a Type 2/4 call that omits the fee-cap fields, and it refuses a type field that
         * disagrees with the fields, which callers often leave out or set wrong. So we resolve
         * the type from the fields, ignore the type field, and fill in the missing fee-cap
         * defaults (see #applyFees) before building.
         */
        private static Transaction buildReversibleTransaction(byte[] nonce, ReversibleTransactionParams params) {
            TransactionType type = params.type();
            Coin gasPriceCoin = RLP.parseCoinNonNullZero(ByteUtil.cloneBytes(params.gasPrice()));

            TransactionBuilder builder = Transaction.builder()
                    .type(type)
                    .isLocalCall(true)
                    .nonce(nonce)
                    .gasLimit(capLocalCallGasLimit(params.gasLimit()))
                    .receiveAddress(params.toAddress())
                    .value(RLP.parseCoinNullZero(ByteUtil.cloneBytes(params.value())))
                    .data(params.data())
                    .chainId(params.chainId());

            applyAccessList(builder, type, params.accessListBytes());
            applyFees(builder, type, gasPriceCoin, params.maxPriorityFeePerGas(), params.maxFeePerGas());
            applyAuthorizationList(builder, type, params.authorizationList());

            return builder.build();
        }

        /**
         * Reads a local call's gas limit as an unsigned number of any width and returns it in at most 8 bytes, capped at
         * Long.MAX_VALUE. Execution reads an 8-byte gas limit as a signed long and any wider one as Long.MAX_VALUE, so
         * without this an 8-byte value of 2^63 or more would be rejected as negative gas, and a zero-padded value could
         * run with far more gas than it states.
         */
        private static byte[] capLocalCallGasLimit(byte[] gasLimit) {
            BigInteger cappedGasLimit = new BigInteger(1, gasLimit).min(BigInteger.valueOf(MAX_LOCAL_CALL_GAS_LIMIT));
            return ByteUtil.longToBytesNoLeadZeroes(cappedGasLimit.longValue());
        }

        private static void applyAccessList(TransactionBuilder builder, TransactionType type, byte[] accessListBytes) {
            if (accessListBytes != null && (type == TransactionType.TYPE_1 || type == TransactionType.TYPE_2 || type == TransactionType.TYPE_4)) {
                builder.accessList(accessListBytes);
            }
        }

        /**
         * Type 2/4 transactions need both maxPriorityFeePerGas and maxFeePerGas set. CallArgumentsToByteArray
         * rejects gasPrice mixed with either fee-cap field and a single fee-cap field given alone, so by the
         * time we get here it's always both caps present, or neither — never just one. When neither was given
         * (Type 4 via authorizationList with no fee info at all), both default to gasPrice.
         */
        private static void applyFees(TransactionBuilder builder, TransactionType type, Coin gasPriceCoin, byte[] maxPriorityFeePerGas, byte[] maxFeePerGas) {
            if (type == TransactionType.TYPE_2 || type == TransactionType.TYPE_4) {
                Coin priority = maxPriorityFeePerGas != null ? RLP.parseCoinNonNullZero(ByteUtil.cloneBytes(maxPriorityFeePerGas)) : gasPriceCoin;
                Coin maxFee = maxFeePerGas != null ? RLP.parseCoinNonNullZero(ByteUtil.cloneBytes(maxFeePerGas)) : gasPriceCoin;
                builder.maxPriorityFeePerGas(priority).maxFeePerGas(maxFee);
            } else {
                builder.gasPrice(gasPriceCoin);
            }
        }

        private static void applyAuthorizationList(TransactionBuilder builder, TransactionType type,
                                                     List<SetCodeAuthorization> authorizationList) {
            if (type == TransactionType.TYPE_4) {
                builder.authorizationList(authorizationList);
            }
        }

        @Override
        public boolean acceptTransactionSignature(byte chainId) {
            // We only allow executing unsigned transactions
            // in the context of a reversible transaction execution.
            return true;
        }

        /**
         * A simulated transaction carries no signature, so there is no public key to recover from it.
         * Native contracts that need the sender's public key still have to run, for example the Bridge
         * deriving the BTC destination of a peg-out from it. They get a fixed placeholder key instead.
         * Which key is used does not change the gas, and a fixed key keeps repeated simulations identical.
         */
        @Override
        public ECKey getKey() {
            return PLACEHOLDER_KEY;
        }

        @Override
        public boolean hasAcceptableSignatureComponents() {
            // Unsigned on purpose, so there are no signature components to check.
            return true;
        }
    }
}
