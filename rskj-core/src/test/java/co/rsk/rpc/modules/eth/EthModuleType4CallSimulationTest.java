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
package co.rsk.rpc.modules.eth;

import co.rsk.config.TestSystemProperties;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.db.RepositorySnapshot;
import co.rsk.test.World;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import co.rsk.util.HexUtils;
import com.typesafe.config.ConfigValueFactory;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.ImportResult;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.util.EthModuleTestUtils;
import org.ethereum.util.TransactionFactoryHelper;
import org.ethereum.util.TransactionTypeRequestCases;
import org.ethereum.vm.GasCost;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


class EthModuleType4CallSimulationTest {

    private static final byte CHAIN_ID = 33; // Constants.REGTEST_CHAIN_ID
    private static final BigInteger SELF_SPONSORED_NONCE = BigInteger.ONE;
    private static final long GAS_ESTIMATION_CAP = 6_800_000L;
    private static final int TUPLES_OVER_THE_CAP = 272;  // 21,000 + 272 * 25,000 = 6,821,000
    private static final int TUPLES_UNDER_THE_CAP = 271; // 21,000 + 271 * 25,000 = 6,796,000
    private static final String REJECTED_OVER_THE_CAP_MESSAGE =
            "Not enough gas for transaction execution: tx needs: 6821000 tx sent: 6800000";

    /** getValue()/setValue(uint256) storage contract, reused from Rskip545RealWorldContractTest. */
    private static final byte[] SIMPLE_STORAGE_INIT = Hex.decode("603980600b6000396000f36004361060205760003560e01c806360fe47b114602557632a1afcd914602d575b600080fd5b600435600055005b60005460005260206000f3");
    private static final byte[] SET_VALUE_42 = Hex.decode("60fe47b1000000000000000000000000000000000000000000000000000000000000002a");
    private static final byte[] GET_VALUE = Hex.decode("2a1afcd9");

    /** Always returns 32-byte 0x2a, regardless of calldata or storage: proves delegated code ran. */
    private static final byte[] CONST42_INIT = Hex.decode("600a80600b6000396000f3602a60005260206000f3");

    /** Always reverts, regardless of calldata: proves a delegated revert propagates through eth_call. */
    private static final byte[] REVERT_INIT = Hex.decode("600580600b6000396000f360006000fd");

    private World world;
    private EthModule eth;
    private EthModuleTestUtils.EthModuleGasEstimation ethGas;
    private RskAddress simpleStorage;
    private RskAddress const42;
    private RskAddress reverter;

    private Account plainEoaWithNoCode;
    private Account authorityA;
    private Account authorityB;

    @BeforeEach
    void setup() {
        world = new World(activateType1Type2Type4FromGenesis());

        ECKey deployerKey = createFundedDeployer();
        createTestAccounts();
        precomputeContractAddresses(deployerKey);

        Block deployBlock = deployContracts(deployerKey);
        assertContractsWereDeployed(deployBlock);

        eth = EthModuleTestUtils.buildBasicEthModule(world);
        ethGas = EthModuleTestUtils.buildBasicEthModuleForGasEstimation(world);
    }

    private static TestSystemProperties activateType1Type2Type4FromGenesis() {
        return new TestSystemProperties(rawConfig ->
                rawConfig
                        .withValue("blockchain.config.consensusRules.rskip543", ConfigValueFactory.fromAnyRef(0))
                        .withValue("blockchain.config.consensusRules.rskip546", ConfigValueFactory.fromAnyRef(0))
                        .withValue("blockchain.config.consensusRules.rskip545", ConfigValueFactory.fromAnyRef(0))
        );
    }

    private ECKey createFundedDeployer() {
        byte[] deployerPk = HashUtil.keccak256("deployer".getBytes());
        ECKey deployerKey = ECKey.fromPrivate(deployerPk);
        Account deployer = new AccountBuilder(world).name("deployer")
                .balance(co.rsk.core.Coin.valueOf(10).multiply(BigInteger.valueOf(1_000_000_000_000_000_000L)))
                .build();
        assertEquals(new RskAddress(deployerKey.getAddress()), deployer.getAddress());
        return deployerKey;
    }

    private void createTestAccounts() {
        plainEoaWithNoCode = new AccountBuilder(world).name("plainEOA_WITH_NO_CODE").balance(co.rsk.core.Coin.valueOf(10).multiply(BigInteger.valueOf(1_000_000_000_000_000_000L))).build();
        authorityA = new AccountBuilder(world).name("authorityA").build();
        authorityB = new AccountBuilder(world).name("authorityB").build();
    }

    private void precomputeContractAddresses(ECKey deployerKey) {
        byte[] deployerAddress = deployerKey.getAddress();
        simpleStorage = new RskAddress(HashUtil.calcNewAddr(deployerAddress, BigInteger.ZERO.toByteArray()));
        const42 = new RskAddress(HashUtil.calcNewAddr(deployerAddress, BigInteger.ONE.toByteArray()));
        reverter = new RskAddress(HashUtil.calcNewAddr(deployerAddress, BigInteger.TWO.toByteArray()));
    }


    private Block deployContracts(ECKey deployerKey) {
        byte[] deployerPk = deployerKey.getPrivKeyBytes();
        Block parent = world.getBlockChain().getBestBlock();
        return mine(parent, List.of(
                deployTx(deployerPk, BigInteger.ZERO, SIMPLE_STORAGE_INIT),
                deployTx(deployerPk, BigInteger.ONE, CONST42_INIT),
                deployTx(deployerPk, BigInteger.TWO, REVERT_INIT)
        ));
    }

    private void assertContractsWereDeployed(Block deployBlock) {
        RepositorySnapshot deployed = world.getRepositoryLocator().snapshotAt(deployBlock.getHeader());
        assertTrue(deployed.getCode(simpleStorage).length > 0, "SimpleStorage not deployed");
        assertTrue(deployed.getCode(const42).length > 0, "Const42 not deployed");
        assertTrue(deployed.getCode(reverter).length > 0, "Reverter not deployed");
    }

    @Test
    void selfAuthorization_signedForRealBroadcastNonce_ethCallShouldRunDelegatedCode() {
        assertEquals("0x", callHex(plainEoaWithNoCode.getAddress(), GET_VALUE, null));

        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);
        String result = callHex(plainEoaWithNoCode.getAddress(), GET_VALUE, List.of(selfAuth));

        // Delegated code runs in the authority's own storage context, and plainEOA's slot 0 was
        // never written, so getValue() returns a real 32-byte zero word - not the empty "0x" a bare, undelegated EOA would return.
        assertEquals("0x" + "00".repeat(32), result,
                "eth_call must simulate the same delegation a real broadcast of this exact, " +
                        "correctly-signed authorization would apply, not silently drop it and run against a bare EOA");
    }

    @Test
    void selfAuthorization_signedForRealBroadcastNonce_estimateGasShouldChargeDelegatedExecution() {
        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);

        long noDelegation = estimate(plainEoaWithNoCode.getAddress(), SET_VALUE_42, null);
        long delegated = estimate(plainEoaWithNoCode.getAddress(), SET_VALUE_42, List.of(selfAuth));

        assertTrue(delegated > noDelegation + GasCost.PER_EMPTY_ACCOUNT_COST,
                "eth_estimateGas must charge for actually executing the delegated setValue(42) (SSTORE), " +
                        "not just the flat per-authorization intrinsic gas, when the tuple carries the real " +
                        "broadcast nonce (senderNonce+1); noDelegation=" + noDelegation + " delegated=" + delegated);
    }

    @Test
    void selfAuthorization_signedForRealBroadcastNonce_actuallySucceedsWhenBroadcast() {
        BigInteger senderNonceBeforeBroadcast = BigInteger.ZERO; // plainEOA current nonce

        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);

        Transaction type4 = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(CHAIN_ID)
                .nonce(senderNonceBeforeBroadcast)
                .gasLimit(BigInteger.valueOf(200_000))
                .maxPriorityFeePerGas(co.rsk.core.Coin.valueOf(1_000_000_000L))
                .maxFeePerGas(co.rsk.core.Coin.valueOf(2_000_000_000L))
                .receiveAddress(plainEoaWithNoCode.getAddress())
                .data(GET_VALUE)
                .value(co.rsk.core.Coin.ZERO)
                .authorizationList(List.of(selfAuth))
                .build();
        type4.sign(plainEoaWithNoCode.getEcKey().getPrivKeyBytes());

        Block parent = world.getBlockChain().getBestBlock();
        Block block = mine(parent, List.of(type4));

        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(block.getHeader());
        assertTrue(DelegationCodeResolver.isDelegatedCode(after.getCode(plainEoaWithNoCode.getAddress())),
                "the exact authorization tuple eth_call/eth_estimateGas silently rejected above " +
                        "must, and does, apply the delegation when actually broadcast");
    }

    @Test
    void firstSelfDelegationOfFundedEoa_receiptGasUsedReflectsRefund() {
        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        Transaction type4 = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(CHAIN_ID)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(200_000))
                .maxPriorityFeePerGas(co.rsk.core.Coin.valueOf(1_000_000_000L))
                .maxFeePerGas(co.rsk.core.Coin.valueOf(2_000_000_000L))
                .receiveAddress(authorityB.getAddress())
                .data(new byte[0])
                .value(co.rsk.core.Coin.ZERO)
                .authorizationList(List.of(selfAuth))
                .build();
        type4.sign(plainEoaWithNoCode.getEcKey().getPrivKeyBytes());

        mine(world.getBlockChain().getBestBlock(), List.of(type4));

        TransactionReceipt receipt = world.getReceiptStore()
                .getInMainChain(type4.getHash().getBytes(), world.getBlockStore())
                .orElseThrow()
                .getReceipt();
        long expected = GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST
                - (GasCost.PER_EMPTY_ACCOUNT_COST - GasCost.PER_AUTH_BASE_COST);
        assertEquals(36_500L, expected);
        assertEquals(expected, receipt.getCumulativeGasLong(), "only tx in its block, so cumulative gas is its gasUsed");
    }

    @Test
    void firstSelfDelegationOfFundedEoa_estimateGasCoversPreRefundPeak_andBroadcastSucceeds() {
        // eth_estimateGas must return the pre-refund peak: a gas limit of only the post-refund
        // gas would not cover the PER_EMPTY_ACCOUNT_COST charged up front.
        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);
        long refund = GasCost.PER_EMPTY_ACCOUNT_COST - GasCost.PER_AUTH_BASE_COST;

        long estimated = estimate(plainEoaWithNoCode.getAddress(), new byte[0], List.of(selfAuth));
        assertTrue(estimated >= GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST,
                "estimate must cover the upfront intrinsic cost; estimated=" + estimated);

        Transaction type4 = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(CHAIN_ID)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(estimated))
                .maxPriorityFeePerGas(co.rsk.core.Coin.valueOf(1_000_000_000L))
                .maxFeePerGas(co.rsk.core.Coin.valueOf(2_000_000_000L))
                .receiveAddress(plainEoaWithNoCode.getAddress())
                .data(new byte[0])
                .value(co.rsk.core.Coin.ZERO)
                .authorizationList(List.of(selfAuth))
                .build();
        type4.sign(plainEoaWithNoCode.getEcKey().getPrivKeyBytes());

        // mine() asserts the receipt is successful.
        mine(world.getBlockChain().getBestBlock(), List.of(type4));

        long gasUsed = world.getReceiptStore()
                .getInMainChain(type4.getHash().getBytes(), world.getBlockStore())
                .orElseThrow()
                .getReceipt()
                .getCumulativeGasLong();
        assertTrue(gasUsed <= estimated - refund,
                "the refund must lower the charged gas below the estimate; gasUsed=" + gasUsed + " estimated=" + estimated);
    }

    @Test
    void selfAuthorization_arbitraryAuthorityAccount_delegationStillApplies() {
        assertEquals("0x", callHex(authorityA.getAddress(), new byte[0], null));

        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        String result = callHex(authorityA.getAddress(), new byte[0], List.of(selfAuth));
        assertEquals("0x" + "00".repeat(31) + "2a", result);
    }

    @Test
    void multipleAuthorizations_eachTupleInTheListIsApplied() {
        SetCodeAuthorization authASelf = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);
        SetCodeAuthorization authBThirdParty = Rskip545TestSupport.createSignedAuthorization(authorityB.getEcKey(), const42, BigInteger.ZERO, CHAIN_ID);
        SetCodeAuthorization authAThirdParty = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, CHAIN_ID);
        SetCodeAuthorization authBSelf = Rskip545TestSupport.createSignedAuthorization(authorityB.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        assertEquals("0x" + "00".repeat(31) + "2a", callHex(authorityA.getAddress(), new byte[0], List.of(authASelf, authBThirdParty))); //runs const42
        assertEquals("0x" + "00".repeat(31) + "2a", callHex(authorityB.getAddress(), new byte[0], List.of(authAThirdParty, authBSelf)));
    }

    @Test
    void invalidAuthorizationTuple_isSkipped_validTuplesStillApply() {
        SetCodeAuthorization valid = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        SetCodeAuthorization invalidNonce = Rskip545TestSupport.createSignedAuthorization(authorityB.getEcKey(), const42, BigInteger.TWO, CHAIN_ID);

        List<SetCodeAuthorization> list = List.of(valid, invalidNonce);

        assertEquals("0x" + "00".repeat(31) + "2a", callHex(authorityA.getAddress(), new byte[0], list));
        assertEquals("0x", callHex(authorityB.getAddress(), new byte[0], list));
    }

    @Test
    void mixedValidAndInvalidAuthorizations_onlyValidOnesAreApplied() {
        ECKey authorityCKey = new ECKey();
        RskAddress authorityC = new RskAddress(authorityCKey.getAddress());

        SetCodeAuthorization validA = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);
        SetCodeAuthorization validB = Rskip545TestSupport.createSignedAuthorization(authorityB.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        SetCodeAuthorization invalidNonce = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), const42, BigInteger.TWO, CHAIN_ID);
        SetCodeAuthorization wrongChainId = Rskip545TestSupport.createSignedAuthorization(authorityCKey, const42, BigInteger.ZERO, (byte) (CHAIN_ID + 1));
        List<SetCodeAuthorization> mixed = List.of(validA, validB, invalidNonce, wrongChainId);

        assertAll(
                () -> assertEquals("0x" + "00".repeat(31) + "2a", callHex(authorityA.getAddress(), new byte[0], mixed), "authorityA's valid tuple must apply"),
                () -> assertEquals("0x" + "00".repeat(31) + "2a", callHex(authorityB.getAddress(), new byte[0], mixed), "authorityB's valid tuple must apply"),
                () -> assertEquals("0x", callHex(plainEoaWithNoCode.getAddress(), new byte[0], mixed), "the nonce-mismatched tuple must not apply"),
                () -> assertEquals("0x", callHex(authorityC, new byte[0], mixed), "the wrong-chainId tuple must not apply")
        );
    }

    @Test
    void delegatedRevert_propagatesAsEthCallRevert() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), reverter, SELF_SPONSORED_NONCE, CHAIN_ID);

        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), plainEoaWithNoCode.getAddress(), new byte[0], List.of(auth), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("revert"), "expected a revert error, got: " + ex.getMessage());
    }

    @Test
    void estimateGas_type4_includesPerAuthorizationIntrinsicGas() {
        RskAddress emptyDelegate = authorityB.getAddress();
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), emptyDelegate, BigInteger.ZERO, CHAIN_ID);

        long baseline = estimate(authorityA.getAddress(), new byte[0], null);
        long withAuthorization = estimate(authorityA.getAddress(), new byte[0], List.of(auth));

        assertTrue(withAuthorization - baseline >= GasCost.PER_EMPTY_ACCOUNT_COST, "expected at least the RSKIP-545 per-authorization intrinsic gas (" + GasCost.PER_EMPTY_ACCOUNT_COST
                        + ") to be added; baseline=" + baseline + " withAuthorization=" + withAuthorization);
    }


    @Test
    void estimateGas_destinationIsDelegated_includesTheResolution() {
        delegateAuthorityAToACodelessAccount();

        long toPlain = estimateTransfer(authorityB.getAddress());
        long toDelegated = estimateTransfer(authorityA.getAddress());

        assertEquals(700L, toDelegated - toPlain,
                "eth_estimateGas must cover the resolution the broadcast will be charged; toPlain="
                        + toPlain + " toDelegated=" + toDelegated);
    }

    @Test
    void call_destinationIsDelegated_failsOnTheResolutionWhenTheGasFallsShort() {
        delegateAuthorityAToACodelessAccount();

        CallArguments shortOfTheResolution = new CallArguments();
        shortOfTheResolution.setFrom(plainEoaWithNoCode.getAddress().toJsonString());
        shortOfTheResolution.setTo(authorityA.getAddress().toJsonString());
        shortOfTheResolution.setGas("0x5334"); // 21,300: covers the intrinsic 21,000 but not the 700 resolution
        CallArgumentsParam params = TransactionFactoryHelper.toCallArgumentsParam(shortOfTheResolution);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));
        assertEquals(-32015, ex.getCode(), "eth_call must fail as the broadcast would, on the resolution: " + ex.getMessage());
    }

    // Mines the type 4 transaction that leaves authorityA delegated to an account with no code
    private void delegateAuthorityAToACodelessAccount() {
        RskAddress codelessDelegate = new RskAddress("0x1234567890123456789012345678901234567890");

        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(
                authorityA.getEcKey(), codelessDelegate, BigInteger.ZERO, CHAIN_ID);

        Transaction delegating = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(CHAIN_ID)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(200_000))
                .maxPriorityFeePerGas(co.rsk.core.Coin.valueOf(1_000_000_000L))
                .maxFeePerGas(co.rsk.core.Coin.valueOf(2_000_000_000L))
                .receiveAddress(plainEoaWithNoCode.getAddress())
                .value(co.rsk.core.Coin.ZERO)
                .authorizationList(List.of(auth))
                .build();
        delegating.sign(plainEoaWithNoCode.getEcKey().getPrivKeyBytes());

        Block block = mine(world.getBlockChain().getBestBlock(), List.of(delegating));
        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(block.getHeader());
        assertTrue(after.isActiveDelegatedEOA(authorityA.getAddress()),
                "fixture must model a destination that is resolved through a delegation");
    }

    private long estimateTransfer(RskAddress to) {
        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), to, new byte[0], null, null);
        return HexUtils.jsonHexToLong(ethGas.estimateGas(params, new BlockIdentifierParam("latest")));
    }

    @Test
    void estimateGas_type4WithAccessList_addsAccessListIntrinsicGas() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, CHAIN_ID);
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress(const42.toJsonString());
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        List<CallArguments.AccessListEntry> accessList = List.of(entry);
        byte[] encoded = AccessListCodec.encodeAccessList(accessList);

        long withoutAccessList = estimate(authorityA.getAddress(), new byte[0], List.of(auth), null);
        long withAccessList = estimate(authorityA.getAddress(), new byte[0], List.of(auth), accessList);

        assertEquals(encoded.length * GasCost.ACCESS_LIST_GAS_PER_BYTE, withAccessList - withoutAccessList, "a Type 4 call with authorizationList must still be charged RSKIP-546's access-list intrinsic gas");
    }

    @Test
    void stateChangesFromDelegatedExecution_areDiscardedAfterTheCall() {
        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(plainEoaWithNoCode.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);

        String result = callHex(plainEoaWithNoCode.getAddress(), SET_VALUE_42, List.of(selfAuth));
        assertEquals("0x", result);

        RepositorySnapshot chainState = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        byte[] eoaCodeAfterCall = chainState.getCode(plainEoaWithNoCode.getAddress());
        assertTrue(eoaCodeAfterCall == null || eoaCodeAfterCall.length == 0, "plainEOA_WITH_NO_CODE must not have been delegated on real chain state");
        assertEquals(BigInteger.ZERO, chainState.getNonce(plainEoaWithNoCode.getAddress()));
    }

    @Test
    void call_type4WithAccessList_executesDelegatedCode() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        List<CallArguments.AccessListEntry> accessList = List.of(accessListEntry(const42));

        CallArgumentsParam params =
                callArgumentsParam(
                        authorityA.getAddress(),
                        authorityA.getAddress(),
                        new byte[0],
                        List.of(auth),
                        accessList);

        String result = eth.call(params, new BlockIdentifierParam("latest"));
        assertEquals("0x" + "00".repeat(31) + "2a", result);
    }

    @Test
    void estimateGas_type4WithAccessList_includesAccessListIntrinsicGas() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, CHAIN_ID);
        List<CallArguments.AccessListEntry> accessList = List.of(accessListEntry(const42));

        byte[] encodedAccessList = AccessListCodec.encodeAccessList(accessList);

        long withoutAccessList = estimate(authorityA.getAddress(), new byte[0], List.of(auth), null);
        long withAccessList = estimate(authorityA.getAddress(), new byte[0], List.of(auth), accessList);
        assertEquals(encodedAccessList.length * GasCost.ACCESS_LIST_GAS_PER_BYTE, withAccessList - withoutAccessList);
    }

    @Test
    void estimateGas_emptyAuthorizationList_rejectsInvalidParams() {
        CallArguments args = new CallArguments();
        args.setFrom(authorityA.getAddress().toJsonString());
        args.setTo(authorityA.getAddress().toJsonString());
        args.setGas("0x5B8D80");
        args.setAuthorizationList(List.of());

        CallArgumentsParam params = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethGas.estimateGas(params, latest));
        assertEquals(-32602, ex.getCode());
    }

    @Test
    void estimateGas_type4_executesDelegatedCode() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);

        long noDelegation = estimate(authorityA.getAddress(), SET_VALUE_42, null);
        long delegated = estimate(authorityA.getAddress(), SET_VALUE_42, List.of(auth));
        long authorizationIntrinsicCost = GasCost.PER_EMPTY_ACCOUNT_COST;

        assertTrue(delegated > noDelegation + authorizationIntrinsicCost, "delegated execution should consume execution gas in addition " + "to the authorization intrinsic cost");
    }

    @Test
    void estimateGas_type4DelegatedExecutionReverts_propagatesError() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), reverter, SELF_SPONSORED_NONCE, CHAIN_ID);
        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> estimate(authorityA.getAddress(), new byte[0], List.of(auth)));

        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("revert"), "expected delegated revert to propagate through eth_estimateGas");
    }

    @Test
    void call_type4_wrongAuthorizationChainId_doesNotApplyDelegation() {
        byte wrongChainId = (byte) (CHAIN_ID + 1);
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, wrongChainId);

        String result = callHex(authorityA.getAddress(), new byte[0], List.of(auth));
        assertEquals("0x", result);

        RepositorySnapshot chainState = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        byte[] code = chainState.getCode(authorityA.getAddress());

        assertAll(
                () -> assertTrue(code == null || code.length == 0, "authorization from another chain must not install delegation"),
                () -> assertEquals(BigInteger.ZERO, chainState.getNonce(authorityA.getAddress()), "invalid authorization must not change authority nonce")
        );
    }

    @Test
    void call_type4WithForeignOuterChainId_isRejected() {
        byte foreignChainId = (byte) (CHAIN_ID + 1);
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, foreignChainId);
        CallArgumentsParam params = callArgumentsParamWithChainId(authorityA.getAddress(), List.of(auth), foreignChainId);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));

        assertEquals(-32602, ex.getCode());
    }

    @Test
    void estimateGas_type4WithForeignOuterChainId_isRejected() {
        byte foreignChainId = (byte) (CHAIN_ID + 1);
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, foreignChainId);
        CallArgumentsParam params = callArgumentsParamWithChainId(authorityA.getAddress(), List.of(auth), foreignChainId);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethGas.estimateGas(params, latest));

        assertEquals(-32602, ex.getCode());
    }

    @Test
    void call_type4WithTheNodeChainId_appliesDelegation() {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParamWithChainId(authorityA.getAddress(), List.of(auth), CHAIN_ID);

        String result = eth.call(params, new BlockIdentifierParam("latest"));

        assertEquals("0x" + "00".repeat(31) + "2a", result, "an explicit chainId matching the node's must still simulate the delegation");
    }

    @Test
    void call_type4_authorizationNonceMismatch_doesNotMutateAuthority() {
        SetCodeAuthorization invalidNonce = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.TWO, CHAIN_ID);

        RepositorySnapshot before = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        BigInteger nonceBefore = before.getNonce(authorityA.getAddress());
        byte[] codeBefore = normalizeCode(before.getCode(authorityA.getAddress()));

        String result = callHex(authorityA.getAddress(), new byte[0], List.of(invalidNonce));
        assertEquals("0x", result);

        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());

        assertAll(
                () -> assertEquals(nonceBefore, after.getNonce(authorityA.getAddress())),
                () -> assertArrayEquals(codeBefore, normalizeCode(after.getCode(authorityA.getAddress())))
        );
    }

    @Test
    void call_type4_executionDoesNotPersistAuthorization() {
        RskAddress authority = authorityA.getAddress();

        RepositorySnapshot before = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        BigInteger nonceBefore = before.getNonce(authority);
        byte[] codeBefore = normalizeCode(before.getCode(authority));

        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);

        String result = callHex(authority, new byte[0], List.of(auth));
        assertEquals("0x" + "00".repeat(31) + "2a", result);

        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());

        assertAll(
                () -> assertEquals(nonceBefore, after.getNonce(authority), "eth_call must not persist the authorization nonce"),
                () -> assertArrayEquals(codeBefore, normalizeCode(after.getCode(authority)), "eth_call must not persist delegation code")
        );
    }

    @Test
    void estimateGas_type4_executionDoesNotPersistAuthorization() {
        RskAddress authority = authorityA.getAddress();

        RepositorySnapshot before = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        BigInteger nonceBefore = before.getNonce(authority);
        byte[] codeBefore = normalizeCode(before.getCode(authority));

        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);

        long estimated = estimate(authority, SET_VALUE_42, List.of(auth));
        assertTrue(estimated > 0);

        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());

        assertAll(
                () -> assertEquals(nonceBefore, after.getNonce(authority), "eth_estimateGas must not persist authorization nonce"),
                () -> assertArrayEquals(codeBefore, normalizeCode(after.getCode(authority)), "eth_estimateGas must not persist delegation code")
        );
    }

    @Test
    void estimateGas_type4_multipleAuthorizationsChargesEachAuthorization() {
        SetCodeAuthorization authA = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), authorityB.getAddress(), BigInteger.ZERO, CHAIN_ID);
        SetCodeAuthorization authB = Rskip545TestSupport.createSignedAuthorization(authorityB.getEcKey(), authorityA.getAddress(), BigInteger.ZERO, CHAIN_ID);

        long withOneAuthorization = estimate(plainEoaWithNoCode.getAddress(), new byte[0], List.of(authA));
        long withTwoAuthorizations = estimate(plainEoaWithNoCode.getAddress(), new byte[0], List.of(authA, authB));

        assertTrue(withTwoAuthorizations - withOneAuthorization >= GasCost.PER_EMPTY_ACCOUNT_COST,
                "each additional authorization must contribute its intrinsic gas; one=" + withOneAuthorization + " two=" + withTwoAuthorizations);
    }

    @Test
    void call_revertedType4_doesNotPersistDelegationOrNonce() {
        RskAddress authority = authorityA.getAddress();

        RepositorySnapshot before = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
        BigInteger nonceBefore = before.getNonce(authority);
        byte[] codeBefore = normalizeCode(before.getCode(authority));

        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), reverter, SELF_SPONSORED_NONCE, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParam(authority, authority, new byte[0], List.of(auth), null);

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, new BlockIdentifierParam("latest")));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("revert"));

        RepositorySnapshot after = world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());

        assertAll(
                () -> assertEquals(nonceBefore, after.getNonce(authority), "reverted eth_call must not persist authority nonce"),
                () -> assertArrayEquals(codeBefore, normalizeCode(after.getCode(authority)), "reverted eth_call must not persist delegation code")
        );
    }

    @Test
    void call_type4BeforeRskip545Activation_isRejectedNotSilentlyExecuted() {
        EthModule ethBeforeActivation = buildEthModuleWithRskip545Inactive();
        SetCodeAuthorization unrelatedAuth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, BigInteger.ZERO, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), const42, new byte[0], List.of(unrelatedAuth), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethBeforeActivation.call(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("not supported before its activation"), "expected a not-yet-active error, got: " + ex.getMessage());
    }

    @Test
    void estimateGas_type4BeforeRskip545Activation_isRejectedNotSilentlyEstimated() {
        EthModule ethBeforeActivation = buildEthModuleWithRskip545Inactive();

        SetCodeAuthorization selfAuth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, SELF_SPONSORED_NONCE, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParam(authorityA.getAddress(), authorityA.getAddress(), SET_VALUE_42, List.of(selfAuth), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethBeforeActivation.estimateGas(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("not supported before its activation"),
                "expected a not-yet-active error, got: " + ex.getMessage());
    }

    private EthModule buildEthModuleWithRskip545Inactive() {
        TestSystemProperties rskip545NotYetActive = new TestSystemProperties(rawConfig -> rawConfig.withValue("blockchain.config.consensusRules.rskip545", ConfigValueFactory.fromAnyRef(1_000_000)));
        TransactionExecutorFactory executorFactory = EthModuleTestUtils.buildCustomExecutorFactory(world, rskip545NotYetActive, null, null, null);
        return EthModuleTestUtils.buildCustomEthModule(world, executorFactory, rskip545NotYetActive);
    }

    @Test
    void estimateGas_contractCreationInitCodeTooLarge_isRejectedNotSilentlyExecuted() {
        byte[] oversizedInitCode = new byte[(int) Constants.getMaxInitCodeSize() + 1];
        System.arraycopy(CONST42_INIT, 0, oversizedInitCode, 0, CONST42_INIT.length);

        CallArguments args = new CallArguments();
        args.setFrom(authorityA.getAddress().toJsonString());
        args.setGas("0x5B8D80");
        args.setData("0x" + Hex.toHexString(oversizedInitCode));
        CallArgumentsParam params = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethGas.estimateGas(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("initcode size"), "expected an init-code-size error, got: " + ex.getMessage());
    }

    @Test
    void call_type4WithContractAsSender_isRejectedNotSilentlyExecuted() {
        // const42 is a real, deployed contract - an invalid `from` for a Type 4 tx per RSKIP-545
        // (the sender must be an EOA, or an EOA already delegated).
        SetCodeAuthorization someAuth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, BigInteger.ZERO, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParam(const42, const42, new byte[0], List.of(someAuth), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("must be an eoa"), "expected an invalid-sender error, got: " + ex.getMessage());
    }

    @Test
    void estimateGas_type4WithContractAsSender_isRejectedNotSilentlyEstimated() {
        SetCodeAuthorization someAuth = Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), simpleStorage, BigInteger.ZERO, CHAIN_ID);
        CallArgumentsParam params = callArgumentsParam(const42, const42, new byte[0], List.of(someAuth), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethGas.estimateGas(params, latest));
        assertTrue(ex.getMessage() != null && ex.getMessage().toLowerCase().contains("must be an eoa"), "expected an invalid-sender error, got: " + ex.getMessage());
    }

    @Test
    void estimateGas_type4OverTheEstimationCapToAContract_isRejected() {
        EthModule ethWithCap = buildEthModuleWithGasEstimationCap();
        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), const42, new byte[0], copiesOfOneAuthorization(TUPLES_OVER_THE_CAP), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethWithCap.estimateGas(params, latest));

        assertAll(
                () -> assertEquals(-32010, ex.getCode()),
                () -> assertEquals(REJECTED_OVER_THE_CAP_MESSAGE, ex.getMessage()));
    }

    @Test
    void estimateGas_type4OverTheEstimationCapToAnEoa_isRejected() {
        EthModule ethWithCap = buildEthModuleWithGasEstimationCap();
        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), authorityB.getAddress(), new byte[0], copiesOfOneAuthorization(TUPLES_OVER_THE_CAP), null);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethWithCap.estimateGas(params, latest));

        assertAll(
                () -> assertEquals(-32010, ex.getCode()),
                () -> assertEquals(REJECTED_OVER_THE_CAP_MESSAGE, ex.getMessage()));
    }

    @Test
    void estimateGas_type4UnderTheEstimationCapToAnEoa_returnsTheIntrinsicCost() {
        EthModule ethWithCap = buildEthModuleWithGasEstimationCap();
        CallArgumentsParam params = callArgumentsParam(plainEoaWithNoCode.getAddress(), authorityB.getAddress(), new byte[0], copiesOfOneAuthorization(TUPLES_UNDER_THE_CAP), null);

        long estimate = HexUtils.jsonHexToLong(ethWithCap.estimateGas(params, new BlockIdentifierParam("latest")));

        assertEquals(6_796_000L, estimate);
    }

    @Test
    void call_type4WithOneAuthorizationAndGasBelowTheIntrinsicCost_isRejected() {
        CallArgumentsParam params = type4CallWithOneAuthorization(const42, 40_000);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));

        assertAll(
                () -> assertEquals(-32010, ex.getCode()),
                () -> assertEquals("Not enough gas for transaction execution: tx needs: 46000 tx sent: 40000", ex.getMessage()));
    }

    @Test
    void call_type4WithOneAuthorizationAndGasEqualToTheIntrinsicCost_succeeds() {
        CallArgumentsParam params = type4CallWithOneAuthorization(authorityB.getAddress(), 46_000);

        assertEquals("0x", eth.call(params, new BlockIdentifierParam("latest")));
    }

    private CallArgumentsParam type4CallWithOneAuthorization(RskAddress to, long gas) {
        CallArguments args = new CallArguments();
        args.setFrom(plainEoaWithNoCode.getAddress().toJsonString());
        args.setTo(to.toJsonString());
        args.setGas(toHex(BigInteger.valueOf(gas)));
        args.setData("0x");
        args.setType("0x4");
        args.setAuthorizationList(List.of(toEntry(signedAuthorization())));
        return TransactionFactoryHelper.toCallArgumentsParam(args);
    }

    private EthModule buildEthModuleWithGasEstimationCap() {
        TestSystemProperties config = new TestSystemProperties(rawConfig -> rawConfig.withValue("rpc.gasEstimationCap", ConfigValueFactory.fromAnyRef(GAS_ESTIMATION_CAP)));
        TransactionExecutorFactory executorFactory = EthModuleTestUtils.buildCustomExecutorFactory(world, config, null, null, null);
        return EthModuleTestUtils.buildCustomEthModule(world, executorFactory, config);
    }

    private List<SetCodeAuthorization> copiesOfOneAuthorization(int count) {
        return Collections.nCopies(count, signedAuthorization());
    }

    private SetCodeAuthorization signedAuthorization() {
        return Rskip545TestSupport.createSignedAuthorization(authorityA.getEcKey(), const42, BigInteger.ZERO, CHAIN_ID);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#rejectedEverywhere")
    void callAndEstimate_shapeRefusedBySend_isRejectedToo(TransactionTypeRequestCases.Shape shape) {
        CallArgumentsParam params = typeRequest(shape);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException callEx = assertThrows(RskJsonRpcRequestException.class, () -> eth.call(params, latest));
        RskJsonRpcRequestException estimateEx = assertThrows(RskJsonRpcRequestException.class, () -> ethGas.estimateGas(params, latest));
        assertAll(
                () -> assertEquals(-32602, callEx.getCode(), "eth_call: " + callEx.getMessage()),
                () -> assertEquals(shape.sendError(), callEx.getMessage(), "eth_call"),
                () -> assertEquals(-32602, estimateEx.getCode(), "eth_estimateGas: " + estimateEx.getMessage()),
                () -> assertEquals(shape.sendError(), estimateEx.getMessage(), "eth_estimateGas"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#accepted")
    void callAndEstimate_typeFollowsFields_areAccepted(TransactionTypeRequestCases.Shape shape) {
        assertCallAndEstimateSimulateTheFields(shape);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#rejectedOnSendOnly")
    void callAndEstimate_ignoreDeclaredType_simulateTheFields(TransactionTypeRequestCases.Shape shape) {
        assertCallAndEstimateSimulateTheFields(shape);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");
        CallArgumentsParam declared = typeRequest(shape);
        CallArgumentsParam undeclared = typeRequest(shape.withType(null));
        assertAll(
                () -> assertEquals(eth.call(undeclared, latest), eth.call(declared, latest), "eth_call"),
                () -> assertEquals(ethGas.estimateGas(undeclared, latest), ethGas.estimateGas(declared, latest),
                        "eth_estimateGas"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#grid")
    void send_typeFollowsFields_andMatchesTheCall(TransactionTypeRequestCases.Shape shape) {
        CallArgumentsParam params = typeRequest(shape);
        if (shape.expectedType() == null) {
            CallArguments args = params.toCallArguments();
            RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class,
                    () -> Transaction.fromCallArguments(args, null, CHAIN_ID));
            assertEquals(-32602, ex.getCode(), ex.getMessage());
            return;
        }
        Transaction sent = Transaction.fromCallArguments(params.toCallArguments(), null, CHAIN_ID);
        shape.assertCarriedBy(sent, accessListEntry(const42));

        BlockIdentifierParam latest = new BlockIdentifierParam("latest");
        String result = eth.call(params, latest);
        assertEquals(shape.expectedType() == TransactionType.TYPE_4, result.endsWith("2a"), "delegated: " + result);

        // The estimate must price the access and authorization lists the send carries.
        sent.sign(authorityA.getEcKey().getPrivKeyBytes());
        long sentCost = sent.transactionCost(world.getConfig().getNetworkConstants(),
                world.getConfig().getActivationConfig().forBlock(world.getBlockChain().getBestBlock().getNumber()),
                world.getBlockTxSignatureCache());
        long estimate = HexUtils.jsonHexToLong(ethGas.estimateGas(params, latest));
        if (shape.expectedType() == TransactionType.TYPE_4) {
            assertTrue(estimate >= sentCost, "estimate " + estimate + " < sent cost " + sentCost);
        } else {
            assertEquals(sentCost, estimate, "estimate vs sent cost");
        }
    }

    private void assertCallAndEstimateSimulateTheFields(TransactionTypeRequestCases.Shape shape) {
        CallArgumentsParam params = typeRequest(shape);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        String result = eth.call(params, latest);
        String estimate = ethGas.estimateGas(params, latest);

        boolean delegates = shape.fields().contains(TransactionTypeRequestCases.Field.AUTHORIZATION_LIST);
        assertAll(
                () -> assertEquals(delegates, result.endsWith("2a"), "delegated code ran: " + result),
                () -> assertTrue(HexUtils.jsonHexToLong(estimate) >= GasCost.TRANSACTION, "estimate: " + estimate));
    }

    private CallArgumentsParam typeRequest(TransactionTypeRequestCases.Shape shape) {
        SetCodeAuthorization auth = Rskip545TestSupport.createSignedAuthorization(
                authorityA.getEcKey(), const42, SELF_SPONSORED_NONCE, CHAIN_ID);
        CallArguments args = new CallArguments();
        args.setFrom(authorityA.getAddress().toJsonString());
        args.setTo(authorityA.getAddress().toJsonString());
        args.setGas("0x5B8D80");
        args.setData("0x");
        args.setValue("0x0");
        args.setNonce("0x0");
        shape.applyTo(args, accessListEntry(const42), toEntry(auth));
        return TransactionFactoryHelper.toCallArgumentsParam(args);
    }

    private static byte[] normalizeCode(byte[] code) {
        return code == null ? new byte[0] : code;
    }

    private CallArguments.AccessListEntry accessListEntry(RskAddress address) {
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress(address.toJsonString());
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        return entry;
    }

    private long estimate(RskAddress to, byte[] data, List<SetCodeAuthorization> authorizationList) {
        return estimate(to, data, authorizationList, null);
    }

    private long estimate(RskAddress to, byte[] data, List<SetCodeAuthorization> authorizationList,
                           List<CallArguments.AccessListEntry> accessList) {
        CallArgumentsParam params = callArgumentsParam(to, to, data, authorizationList, accessList);
        String hex = ethGas.estimateGas(params, new BlockIdentifierParam("latest"));
        return HexUtils.jsonHexToLong(hex);
    }

    private String callHex(RskAddress to, byte[] data, List<SetCodeAuthorization> authorizationList) {
        CallArgumentsParam params = callArgumentsParam(to, to, data, authorizationList, null);
        return eth.call(params, new BlockIdentifierParam("latest"));
    }

    private CallArgumentsParam callArgumentsParam(RskAddress from, RskAddress to, byte[] data,
                                                   List<SetCodeAuthorization> authorizationList,
                                                   List<CallArguments.AccessListEntry> accessList) {
        CallArguments args = new CallArguments();
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());
        args.setGas("0x5B8D80");
        args.setData(data == null || data.length == 0 ? "0x" : "0x" + Hex.toHexString(data));
        args.setType("0x4");
        if (authorizationList != null && !authorizationList.isEmpty()) {
            args.setAuthorizationList(authorizationList.stream().map(this::toEntry).toList());
        }
        if (accessList != null) {
            args.setAccessList(accessList);
        }
        return TransactionFactoryHelper.toCallArgumentsParam(args);
    }

    private CallArgumentsParam callArgumentsParamWithChainId(RskAddress authority,
                                                             List<SetCodeAuthorization> authorizationList,
                                                             byte chainId) {
        CallArguments args = new CallArguments();
        args.setFrom(authority.toJsonString());
        args.setTo(authority.toJsonString());
        args.setGas("0x5B8D80");
        args.setData("0x");
        args.setType("0x4");
        args.setChainId(toHex(BigInteger.valueOf(Byte.toUnsignedInt(chainId))));
        args.setAuthorizationList(authorizationList.stream().map(this::toEntry).toList());
        return TransactionFactoryHelper.toCallArgumentsParam(args);
    }

    private CallArguments.AuthorizationListEntry toEntry(SetCodeAuthorization auth) {
        CallArguments.AuthorizationListEntry entry = new CallArguments.AuthorizationListEntry();
        entry.setChainId(toHex(auth.getChainId()));
        entry.setAddress(auth.getAddress().toJsonString());
        entry.setNonce(toHex(auth.getNonceAsInteger()));
        byte yParity = (byte) (auth.getSignature().getV() - Transaction.LOWER_REAL_V);
        entry.setYParity(toHex(BigInteger.valueOf(yParity)));
        entry.setR(toHex(auth.getSignature().getR()));
        entry.setS(toHex(auth.getSignature().getS()));
        return entry;
    }

    private static String toHex(BigInteger value) {
        return "0x" + value.toString(16);
    }

    private Transaction deployTx(byte[] deployerPk, BigInteger nonce, byte[] initCode) {
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_2)
                .chainId(CHAIN_ID)
                .nonce(nonce)
                .gasLimit(BigInteger.valueOf(300_000))
                .maxPriorityFeePerGas(co.rsk.core.Coin.valueOf(1_000_000_000L))
                .maxFeePerGas(co.rsk.core.Coin.valueOf(2_000_000_000L))
                .data(initCode)
                .value(co.rsk.core.Coin.ZERO)
                .build();
        tx.sign(deployerPk);
        return tx;
    }

    private Block mine(Block parent, List<Transaction> txs) {
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(parent)
                .transactions(txs)
                .build();
        ImportResult result = world.getBlockChain().tryToConnect(block);
        assertEquals(ImportResult.IMPORTED_BEST, result);
        for (Transaction tx : txs) {
            TransactionReceipt receipt = world.getReceiptStore()
                    .getInMainChain(tx.getHash().getBytes(), world.getBlockStore())
                    .orElseThrow()
                    .getReceipt();
            assertTrue(receipt.isSuccessful(), "deploy tx failed: " + tx.getHash());
        }
        return block;
    }
}
