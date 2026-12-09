/*
 * This file is part of RskJ
 * Copyright (C) 2018 RSK Labs Ltd.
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

package co.rsk.rpc.modules.eth;

import co.rsk.core.RskAddress;
import co.rsk.core.Wallet;
import co.rsk.net.TransactionGateway;
import co.rsk.util.RLPException;
import org.ethereum.config.Constants;
import org.ethereum.core.Account;
import org.ethereum.core.ImmutableTransaction;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionPool;
import org.ethereum.core.TransactionPoolAddResult;
import org.ethereum.core.exception.TransactionException;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.rpc.parameters.HexDataParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import java.util.function.Supplier;

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

public class EthModuleTransactionBase implements EthModuleTransaction {

    protected static final Logger LOGGER = LoggerFactory.getLogger("web3");
    public static final String ERR_COULD_NOT_FIND_ACCOUNT = "Could not find account for address: ";
    private static final String ERR_INVALID_SIGNATURE = "Invalid transaction signature";
    private final Wallet wallet;
    private final TransactionPool transactionPool;
    private final Constants constants;
    private final TransactionGateway transactionGateway;

    public EthModuleTransactionBase(Constants constants, Wallet wallet, TransactionPool transactionPool, TransactionGateway transactionGateway) {
        this.wallet = wallet;
        this.transactionPool = transactionPool;
        this.constants = constants;
        this.transactionGateway = transactionGateway;
    }

    @Override
    public synchronized String sendTransaction(CallArgumentsParam argsParam) {
        CallArguments args = argsParam.toCallArguments();
        if (args.getFrom() == null) {
            throw invalidParamError("from is null");
        }

        Account senderAccount = this.wallet.getAccount(new RskAddress(args.getFrom()));
        if (senderAccount == null) {
            throw RskJsonRpcRequestException.invalidParamError(ERR_COULD_NOT_FIND_ACCOUNT + args.getFrom());
        }

        String txHash = null;

        try {
            synchronized (transactionPool) {
                // Resolved outside the parse catch: a pending-state failure is a node fault, not bad input.
                if (args.getNonce() == null) {
                    args.setNonce(getAccountNextNonce(senderAccount).get());
                }
                Transaction tx;
                try {
                    tx = Transaction.fromCallArguments(args, null, constants.getChainId());
                } catch (IllegalArgumentException e) {
                    throw invalidParamError("Invalid transaction: " + e.getMessage(), e);
                }
                tx.sign(senderAccount.getEcKey().getPrivKeyBytes());
                tx.checkInvalidChain(constants);
                TransactionPoolAddResult result = transactionGateway.receiveTransaction(new ImmutableTransaction(tx.getEncoded()));
                if (!result.transactionsWereAdded()) {
                    throw RskJsonRpcRequestException.transactionError(result.getErrorMessage());
                }

                txHash = tx.getHash().toJsonString();
            }

            return txHash;

        } finally {
            LOGGER.debug("eth_sendTransaction({}): {}", args, txHash);
        }
    }

    @Nonnull
    private Supplier<String> getAccountNextNonce(Account senderAccount) {
        return () -> transactionPool.getPendingState().getNonce(senderAccount.getAddress()).toString();
    }

    @Override
    public String sendRawTransaction(HexDataParam rawData) {
        String s = null;
        try {
            Transaction tx;
            try {
                tx = new ImmutableTransaction(rawData.getRawDataBytes());
                if (tx.isLegacyGasLimitEncodedEmpty()) {
                    throw invalidParamError("Missing parameter, gasPrice, gas or value");
                }
                tx.checkInvalidChain(constants);
            } catch (RLPException e) {
                throw invalidParamError("Invalid input: " + e.getMessage(), e);
            } catch (IllegalArgumentException | TransactionException e) {
                throw invalidParamError("Invalid transaction: " + e.getMessage(), e);
            }

            // Outside the parse catch: a pool or state fault is a node fault, not bad input.
            TransactionPoolAddResult result;
            try {
                result = transactionGateway.receiveTransaction(tx);
            } catch (IllegalArgumentException e) {
                // BC throws for an r that is not a curve point. Reuses the pool's recovery; retries it only if it threw.
                RskAddress sender;
                try {
                    sender = tx.getSender();
                } catch (IllegalArgumentException invalidSignature) {
                    throw invalidParamError(ERR_INVALID_SIGNATURE, invalidSignature);
                }
                if (RskAddress.nullAddress().equals(sender)) {
                    throw invalidParamError(ERR_INVALID_SIGNATURE, e);
                }
                throw e;
            }

            if (!result.transactionsWereAdded()) {
                // Native yields the null address. Read what the pool recovered; never recover on a refusal.
                if (RskAddress.nullAddress().equals(tx.getRecoveredSender())) {
                    throw invalidParamError(ERR_INVALID_SIGNATURE);
                }
                throw RskJsonRpcRequestException.transactionError(result.getErrorMessage());
            }

            return tx.getHash().toJsonString();
        } finally {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("eth_sendRawTransaction({}): {}", rawData, s);
            }
        }
    }
}
