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
package co.rsk.rpc.modules.eth;

import co.rsk.bitcoinj.store.BlockStoreException;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.core.ReversibleTransactionExecutor;
import co.rsk.core.RskAddress;
import co.rsk.core.exception.TransactionExecutionRejectedException;
import co.rsk.core.bc.AccountInformationProvider;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import co.rsk.peg.BridgeState;
import co.rsk.peg.BridgeSupport;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.rpc.ExecutionBlockRetriever;
import co.rsk.trie.Trie;
import co.rsk.trie.TrieStoreImpl;
import co.rsk.util.HexUtils;
import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.tuple.Pair;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.Block;
import org.ethereum.core.Blockchain;
import org.ethereum.core.CallTransaction;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.TransactionPool;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.db.MutableRepository;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.converters.CallArgumentsQuantities;
import org.ethereum.rpc.converters.CallArgumentsToByteArray;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.rpc.parameters.HexAddressParam;
import org.ethereum.rpc.parameters.HexDataParam;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.GasCost;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.OverrideablePrecompiledContracts;
import org.ethereum.vm.program.ProgramResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static java.util.Arrays.copyOfRange;
import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

// TODO add all RPC methods
public class EthModule
        implements EthModuleWallet, EthModuleTransaction {

    private static final Logger LOGGER = LoggerFactory.getLogger("web3");

    private static final CallTransaction.Function ERROR_ABI_FUNCTION = CallTransaction.Function.fromSignature("Error", "string");
    private static final byte[] ERROR_ABI_FUNCTION_SIGNATURE = ERROR_ABI_FUNCTION.encodeSignature(); //08c379a0

    private final Blockchain blockchain;
    private final TransactionPool transactionPool;
    private final ReversibleTransactionExecutor reversibleTransactionExecutor;
    private final ExecutionBlockRetriever executionBlockRetriever;
    private final RepositoryLocator repositoryLocator;
    private final EthModuleWallet ethModuleWallet;
    private final EthModuleTransaction ethModuleTransaction;
    private final BridgeConstants bridgeConstants;
    private final BridgeSupportFactory bridgeSupportFactory;
    private final byte chainId;
    private final long gasEstimationCap;
    private final long gasCallCap;
    private final ActivationConfig activationConfig;
    private final PrecompiledContracts precompiledContracts;
    private final boolean allowCallStateOverride;
    private final StateOverrideApplier stateOverrideApplier;

    public EthModule(
            BridgeConstants bridgeConstants,
            byte chainId,
            Blockchain blockchain,
            TransactionPool transactionPool,
            ReversibleTransactionExecutor reversibleTransactionExecutor,
            ExecutionBlockRetriever executionBlockRetriever,
            RepositoryLocator repositoryLocator,
            EthModuleWallet ethModuleWallet,
            EthModuleTransaction ethModuleTransaction,
            BridgeSupportFactory bridgeSupportFactory,
            long gasEstimationCap,
            long gasCallCap,
            ActivationConfig activationConfig,
            PrecompiledContracts precompiledContracts,
            boolean allowCallStateOverride,
            StateOverrideApplier stateOverrideApplier) {
        this.chainId = chainId;
        this.blockchain = blockchain;
        this.transactionPool = transactionPool;
        this.reversibleTransactionExecutor = reversibleTransactionExecutor;
        this.executionBlockRetriever = executionBlockRetriever;
        this.repositoryLocator = repositoryLocator;
        this.ethModuleWallet = ethModuleWallet;
        this.ethModuleTransaction = ethModuleTransaction;
        this.bridgeConstants = bridgeConstants;
        this.bridgeSupportFactory = bridgeSupportFactory;
        this.gasEstimationCap = gasEstimationCap;
        this.gasCallCap = gasCallCap;
        this.activationConfig = activationConfig;
        this.precompiledContracts = precompiledContracts;
        this.allowCallStateOverride = allowCallStateOverride;
        this.stateOverrideApplier = stateOverrideApplier;
    }

    @Override
    public String[] accounts() {
        return ethModuleWallet.accounts();
    }

    public Map<String, Object> bridgeState() throws IOException, BlockStoreException {
        Block bestBlock = blockchain.getBestBlock();
        Repository track = repositoryLocator.startTrackingAt(bestBlock.getHeader());

        BridgeSupport bridgeSupport = bridgeSupportFactory.newInstance(
                track, bestBlock, null);

        byte[] result = bridgeSupport.getStateForDebugging();

        BridgeState state = BridgeState.create(bridgeConstants, result, null);

        return state.stateToMap();
    }

    public String call(CallArgumentsParam argsParam, BlockIdentifierParam bnOrId) {
        return call(argsParam, bnOrId, Collections.emptyList());
    }

    public String call(CallArgumentsParam argsParam, BlockIdentifierParam bnOrId, List<AccountOverride> accountOverrideList) {
        boolean shouldPerformStateOverride = accountOverrideList != null && !accountOverrideList.isEmpty();

        validateStateOverrideAllowance(shouldPerformStateOverride);

        ExecutionBlockRetriever.Result result = executionBlockRetriever.retrieveExecutionBlock(bnOrId.getIdentifier());
        Block block = result.getBlock();

        OverrideablePrecompiledContracts overrideablePrecompiledContracts = getOverridablePrecompiledContracts();

        MutableRepository mutableRepository = prepareRepository(result, block, shouldPerformStateOverride, accountOverrideList, overrideablePrecompiledContracts);

        CallArguments callArgs = argsParam.toCallArguments();
        CallArgumentsQuantities.requireWellFormed(callArgs);

        String hReturn = null;
        try {
            ProgramResult programResult = mutableRepository != null
                    ? callConstant(callArgs, block, mutableRepository, overrideablePrecompiledContracts)
                    : callConstant(callArgs, block);
            handleTransactionRevertIfHappens(programResult);
            handleTransactionExceptionIfHappens("eth_call", programResult);
            hReturn = HexUtils.toUnformattedJsonHex(programResult.getHReturn());
            return hReturn;
        } catch (TransactionExecutionRejectedException e) {
            throw RskJsonRpcRequestException.transactionError(e.getMessage());
        } finally {
            LOGGER.debug("eth_call(): {}", hReturn);
        }
    }

    @VisibleForTesting
    public ProgramResult callConstant(CallArguments args, Block executionBlock) {
        CallArgumentsToByteArray hexArgs = new CallArgumentsToByteArray(args);
        ReversibleTransactionExecutor.ReversibleTransactionParams params = buildParams(hexArgs, hexArgs.gasLimitForCall(this.gasCallCap), this.chainId);
        return reversibleTransactionExecutor.executeTransactionAtBlock(executionBlock, executionBlock.getCoinbase(), params);
    }

    public ProgramResult callConstant(CallArguments args, Block executionBlock,
                                       MutableRepository snapshot, OverrideablePrecompiledContracts precompiledContracts) {
        CallArgumentsToByteArray hexArgs = new CallArgumentsToByteArray(args);
        ReversibleTransactionExecutor.ReversibleTransactionParams params = buildParams(hexArgs, hexArgs.gasLimitForCall(this.gasCallCap), this.chainId);
        return reversibleTransactionExecutor.executeTransactionOnSnapshot(snapshot, executionBlock, executionBlock.getCoinbase(), precompiledContracts, params);
    }

    private void validateStateOverrideAllowance(boolean shouldPerformStateOverride) {
        if (shouldPerformStateOverride && !allowCallStateOverride) {
            throw invalidParamError("State override is not allowed");
        }
    }

    private MutableRepository prepareRepository(ExecutionBlockRetriever.Result result,
                                                Block block,
                                                boolean shouldPerformStateOverride,
                                                List<AccountOverride> accountOverrideList,
                                                OverrideablePrecompiledContracts overrideablePrecompiledContracts) {
        MutableRepository mutableRepository = null;

        if (result.getFinalState() != null) {
            mutableRepository = new MutableRepository(new TrieStoreImpl(new HashMapDB()), result.getFinalState());
        }

        if (shouldPerformStateOverride) {
            if (mutableRepository == null) {
                mutableRepository = (MutableRepository) repositoryLocator.snapshotAt(block.getHeader());
            }
            applyStateOverride(block, mutableRepository, accountOverrideList, overrideablePrecompiledContracts);
        }

        return mutableRepository;
    }

    private void applyStateOverride(Block block, MutableRepository mutableRepository, List<AccountOverride> accountOverrideList, OverrideablePrecompiledContracts overrideablePrecompiledContracts) {
        ActivationConfig.ForBlock blockActivations = activationConfig.forBlock(block.getNumber());
        // Get all addresses that have modifications but are not precompiled contracts
        // (We're assuming that If "movePrecompiledTo" is present, then the address should be a precompiled,
        // and if it's not, validations will take care of it)
        List<RskAddress> dirtyAddresses = accountOverrideList.stream().
                filter(accountOverride -> accountOverride.getMovePrecompileToAddress() == null)
                .map(AccountOverride::getAddress)
                .toList();
        for (AccountOverride accountOverride : accountOverrideList) {
            PrecompiledContracts.PrecompiledContract precompiledContract = overrideablePrecompiledContracts
                    .getContractForAddress(blockActivations, DataWord.valueFromHex(accountOverride.getAddress().toHexString()));
            if (precompiledContract != null) {
                stateOverrideApplier.validateOperationOverPrecompiledContract(accountOverride, dirtyAddresses);
            }
            stateOverrideApplier.applyToRepository(block, mutableRepository, accountOverride, overrideablePrecompiledContracts);
        }
    }

    public String estimateGas(CallArgumentsParam args, @Nonnull BlockIdentifierParam bnOrId) {
        ExecutionBlockRetriever.Result result = executionBlockRetriever.retrieveExecutionBlock(bnOrId.getIdentifier());
        Block block = result.getBlock();
        Trie finalState = result.getFinalState();
        RepositorySnapshot snapshot = finalState == null
                ? repositoryLocator.snapshotAt(block.getHeader())
                : new MutableRepository(new TrieStoreImpl(new HashMapDB()), finalState);

        String estimation = null;
        try {
            CallArguments callArgs = args.toCallArguments();
            CallArgumentsQuantities.requireWellFormed(callArgs);
            CallArgumentsToByteArray hexArgs = new CallArgumentsToByteArray(callArgs);
            ReversibleTransactionExecutor.ReversibleTransactionParams params = buildParams(hexArgs, ByteUtil.longToBytes(gasEstimationCap), this.chainId);

            TransactionExecutor executor = reversibleTransactionExecutor.estimateGas(
                    block,
                    block.getCoinbase(),
                    snapshot,
                    params
            );

            ProgramResult res = executor.getResult();
            handleTransactionRevertIfHappens(res);
            handleTransactionExceptionIfHappens("eth_estimateGas", res);

            estimation = internalEstimateGas(executor.getResult());

            return estimation;
        } catch (TransactionExecutionRejectedException e) {
            throw RskJsonRpcRequestException.transactionError(e.getMessage());
        } finally {
            LOGGER.debug("eth_estimateGas(): {}", estimation);
        }
    }

    public List<Transaction> ethPendingTransactions() {
        return ethModuleWallet.ethPendingTransactions();
    }

    protected String internalEstimateGas(ProgramResult reversibleExecutionResult) {
        long estimatedGas = reversibleExecutionResult.getMovedRemainingGasToChild() ?
                reversibleExecutionResult.getGasUsed() + reversibleExecutionResult.getDeductedRefund() :
                reversibleExecutionResult.getMaxGasUsed();

        if (reversibleExecutionResult.isCallWithValuePerformed()) {
            estimatedGas += GasCost.STIPEND_CALL;
        }

        // ensure not returning blockGasLimit+stipend
        if (estimatedGas > gasEstimationCap) {
            LOGGER.warn("Estimation {} was bigger than cap {}", estimatedGas, gasEstimationCap);
            estimatedGas = gasEstimationCap;
        }

        return HexUtils.toQuantityJsonHex(estimatedGas);
    }

    @Override
    public String sendTransaction(CallArgumentsParam args) {
        return ethModuleTransaction.sendTransaction(args);
    }

    @Override
    public String sendRawTransaction(HexDataParam rawData) {
        return ethModuleTransaction.sendRawTransaction(rawData);
    }

    @Override
    public String sign(String addr, String data) {
        return ethModuleWallet.sign(addr, data);
    }

    public String chainId() {
        return HexUtils.toJsonHex(new byte[]{chainId});
    }

    public String getCode(HexAddressParam address, String blockId) {
        if (blockId == null) {
            throw new NullPointerException();
        }

        String s = null;
        RskAddress addr = address.getAddress();
        try {

            AccountInformationProvider accountInformationProvider = getAccountInformationProvider(blockId);

            if (accountInformationProvider != null) {
                byte[] code = accountInformationProvider.getCode(addr);

                // Code can be null, if there is no account.
                if (code == null) {
                    code = new byte[0];
                }

                s = HexUtils.toUnformattedJsonHex(code);
            }

            return s;
        } finally {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("eth_getCode({}, {}): {}", addr.toHexString(), blockId, s);
            }
        }
    }

    private AccountInformationProvider getAccountInformationProvider(String id) {
        switch (id.toLowerCase()) {
            case "pending":
                return transactionPool.getPendingState();
            case "earliest":
                return repositoryLocator.snapshotAt(blockchain.getBlockByNumber(0).getHeader());
            case "latest":
                return repositoryLocator.snapshotAt(blockchain.getBestBlock().getHeader());
            default:
                try {
                    long blockNumber = HexUtils.stringHexToBigInteger(id).longValue();
                    Block requestedBlock = blockchain.getBlockByNumber(blockNumber);
                    if (requestedBlock != null) {
                        return repositoryLocator.snapshotAt(requestedBlock.getHeader());
                    }
                    return null;
                } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
                    throw invalidParamError("invalid blocknumber " + id);
                }
        }
    }

    private static ReversibleTransactionExecutor.ReversibleTransactionParams buildParams(CallArgumentsToByteArray hexArgs, byte[] gasLimit, byte nodeChainId) {
        TransactionType type = hexArgs.resolveType();
        return new ReversibleTransactionExecutor.ReversibleTransactionParams(
                hexArgs.getGasPrice(),
                gasLimit,
                hexArgs.getToAddress(),
                hexArgs.getValue(),
                hexArgs.getData(),
                hexArgs.getFromAddress(),
                hexArgs.getAuthorizationList(),
                hexArgs.getChainId(type, nodeChainId),
                type,
                hexArgs.getAccessListBytes(),
                hexArgs.getMaxPriorityFeePerGasBytes(),
                hexArgs.getMaxFeePerGasBytes()
        );
    }

    /**
     * Look for { Error("msg") } function, if it matches decode the "msg" param.
     * The 4 first bytes are the function signature.
     *
     * @param programResult contains the result of execution of a smart contract
     * @return revert reason and revert data. reason may be nullable or empty
     */
    public static Pair<String, byte[]> decodeProgramRevert(ProgramResult programResult) {
        byte[] bytes = programResult.getHReturn();
        if (bytes == null) {

            return Pair.of(null, null);
        }

        if (bytes.length < 4) {

            return Pair.of(null, bytes);
        }

        final byte[] signature = copyOfRange(bytes, 0, 4);
        if (!Arrays.equals(signature, ERROR_ABI_FUNCTION_SIGNATURE)) {

            return Pair.of(null, bytes);
        }

        final Object[] decode = ERROR_ABI_FUNCTION.decode(bytes);
        if (decode == null || decode.length == 0) {

            return Pair.of(null, bytes);
        }

        return Pair.of((String) decode[0], bytes);
    }

    private void handleTransactionRevertIfHappens(ProgramResult res) {
        if (res.isRevert()) {
            Pair<String, byte[]> programRevert = decodeProgramRevert(res);
            String revertReason = programRevert.getLeft();
            byte[] revertData = programRevert.getRight();

            if (revertData == null) {
                throw RskJsonRpcRequestException.transactionRevertedExecutionError();
            }

            if (revertReason == null) {
                throw RskJsonRpcRequestException.transactionRevertedExecutionError(revertData);
            }

            throw RskJsonRpcRequestException.transactionRevertedExecutionError(revertReason, revertData);
        }
    }

    private void handleTransactionExceptionIfHappens(String method, ProgramResult res) {
        Exception exception = res.getException();
        if (exception != null) {
            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("{}(): execution failed: {}", method, exception.toString());
            }
            throw RskJsonRpcRequestException.transactionExecutionFailedError();
        }
    }

    public OverrideablePrecompiledContracts getOverridablePrecompiledContracts() {
        return new OverrideablePrecompiledContracts(precompiledContracts);
    }

}
