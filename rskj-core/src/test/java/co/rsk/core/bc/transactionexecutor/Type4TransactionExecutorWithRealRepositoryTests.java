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
package co.rsk.core.bc.transactionexecutor;

import co.rsk.core.BlockDifficulty;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.core.bc.transactionexecutor.helper.Type4TransactionExecutorHelperTest;
import co.rsk.crypto.Keccak256;
import co.rsk.db.MutableTrieImpl;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.peg.RepositoryBtcBlockStoreWithCache;
import co.rsk.trie.Trie;
import co.rsk.trie.TrieStore;
import co.rsk.trie.TrieStoreImpl;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.SignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.bouncycastle.util.BigIntegers;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.Secp256k1;
import org.ethereum.crypto.signature.Secp256k1Service;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.datasource.HashMapDB;
import org.mockito.MockedStatic;
import org.ethereum.db.MutableRepository;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.GasCost;
import org.ethereum.vm.trace.ProgramTraceProcessor;
import org.ethereum.vm.trace.SummarizedProgramTrace;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.exception.VMException;
import org.ethereum.vm.program.invoke.ProgramInvoke;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.SignatureException;
import java.util.List;

import static org.ethereum.util.ByteUtil.EMPTY_BYTE_ARRAY;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Type 4 transaction executor integration tests backed by a real {@link MutableRepository}.
 * Uses mocked outer execution where VM behavior is not under test, and a full VM path via
 * {@link ProgramInvokeFactoryImpl} for delegation context and gas/refund accounting.
 */
class Type4TransactionExecutorWithRealRepositoryTests extends Type4TransactionExecutorHelperTest {

    private static final byte[] ARBITRARY_CONTRACT_CODE = Hex.decode("60006000f3");
    /** Maps onto compressed-key header 31, which recovers successfully to the wrong authority. */
    private static final int COMPRESSED_KEY_Y_PARITY = 4;
    private static final byte[] DELEGATED_PREFIX_ONLY = new byte[] {(byte) 0xef, 0x01, 0x00};
    private static final byte[] DELEGATED_WRONG_LENGTH = new byte[] {(byte) 0xef, 0x01, 0x00, 0x01};
    /** Stores 0x42 at slot 0, then stores ADDRESS at slot 1. */
    private static final byte[] DELEGATION_CONTEXT_PROBE = Hex.decode("60426000553060015500");
    private static final long DELEGATION_REPLACEMENT_REFUND =
            GasCost.PER_EMPTY_ACCOUNT_COST - GasCost.PER_AUTH_BASE_COST;
    // Adds one to slot 0, so a frame that runs it leaves a trace and a frame that does not leaves none.
    private final byte[] SLOT_ZERO_COUNTER = Hex.decode("60005460010160005500");
    private final String RESOLUTION_HALT = "Not enough gas to resolve the delegated destination";

    // -------------------------------------------------------------------------
    // Invalid authorization handling
    // -------------------------------------------------------------------------

    @Test
    void tupleWithNonceAtMaxUint64MinusOne_isSkippedWhileSiblingTupleApplies() {
        BigInteger maxUint64MinusOne = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

        assertOnlyOffendingTupleIsSkipped(
                createValidAuthorizationTuple(
                        delegatedAddress, maxUint64MinusOne, constants.getChainId(), authorityKey));
    }

    @Test
    void tupleWithOutOfRangeYParity_isSkippedWhileSiblingTupleApplies() {
        SetCodeAuthorization signed = createValidAuthorizationTuple(
                delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey);

        assertOnlyOffendingTupleIsSkipped(withSignature(signed, ECDSASignature.fromComponents(
                BigIntegers.asUnsignedByteArray(signed.getSignature().getR()),
                BigIntegers.asUnsignedByteArray(signed.getSignature().getS()),
                (byte) (Transaction.LOWER_REAL_V + COMPRESSED_KEY_Y_PARITY))));
    }

    @Test
    void tupleWithZeroSignatureR_isSkippedWhileSiblingTupleApplies() {
        SetCodeAuthorization signed = createValidAuthorizationTuple(
                delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey);

        assertOnlyOffendingTupleIsSkipped(withSignature(signed, ECDSASignature.fromComponents(
                BigIntegers.asUnsignedByteArray(BigInteger.ZERO),
                BigIntegers.asUnsignedByteArray(signed.getSignature().getS()),
                signed.getSignature().getV())));
    }

    @Test
    void tupleRecoveringZeroAuthority_isSkippedWhileSiblingTupleApplies() throws SignatureException {
        SetCodeAuthorization offendingTuple = createValidAuthorizationTuple(
                createRandomAddress(), ZERO_NONCE, constants.getChainId(), authorityKey);
        SkippedTupleScenario scenario = prepareSkippedTupleScenario(offendingTuple);

        ECKey zeroAddressKey = mock(ECKey.class);
        when(zeroAddressKey.getAddress()).thenReturn(new byte[RskAddress.LENGTH_IN_BYTES]);

        Secp256k1Service realService = Secp256k1.getInstance();
        Secp256k1Service stubbedService = mock(Secp256k1Service.class, delegatesTo(realService));
        doReturn(zeroAddressKey).when(stubbedService)
                .signatureToKey(aryEq(offendingTuple.getSigningHash()), any());

        try (MockedStatic<Secp256k1> secp256k1 = mockStatic(Secp256k1.class)) {
            secp256k1.when(Secp256k1::getInstance).thenReturn(stubbedService);

            assertTrue(newExecutorWithRealSignatureCache(scenario.tx(), scenario.repository())
                    .executeTransaction());
        }

        assertSiblingTupleApplied(scenario);
        assertAuthorityStateUnchanged(
                scenario.repository(), RskAddress.ZERO_ADDRESS, EMPTY_CODE, ZERO_NONCE);
    }

    private void assertOnlyOffendingTupleIsSkipped(SetCodeAuthorization offendingTuple) {
        SkippedTupleScenario scenario = prepareSkippedTupleScenario(offendingTuple);

        assertTrue(newExecutorWithRealSignatureCache(scenario.tx(), scenario.repository())
                .executeTransaction());

        assertSiblingTupleApplied(scenario);
    }

    private SkippedTupleScenario prepareSkippedTupleScenario(SetCodeAuthorization offendingTuple) {
        MutableRepository repository = createRepository();
        ECKey siblingAuthorityKey = new ECKey();
        RskAddress siblingAuthority = new RskAddress(siblingAuthorityKey.getAddress());

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        prepareAuthority(repository, siblingAuthority, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        SetCodeAuthorization siblingTuple = createValidAuthorizationTuple(
                delegatedAddress, ZERO_NONCE, constants.getChainId(), siblingAuthorityKey);

        Transaction built = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                offendingTuple,
                siblingTuple
        );
        Transaction tx = Transaction.fromRaw(built.getEncoded());
        assertArrayEquals(built.getEncoded(), tx.getEncoded(),
                "Offending tuple must survive a raw encoding round trip unchanged");
        assertEquals(built.getHash(), tx.getHash());
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        return new SkippedTupleScenario(repository, tx, siblingAuthority);
    }

    private void assertSiblingTupleApplied(SkippedTupleScenario scenario) {
        MutableRepository repository = scenario.repository();

        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ZERO_NONCE);
        assertAuthorityDelegatedTo(repository, scenario.siblingAuthority(), delegatedAddress);
        assertEquals(ONE_NONCE, repository.getNonce(scenario.siblingAuthority()));
        assertValueTransferredToReceiver(repository, receiver, 2);
    }

    private record SkippedTupleScenario(
            MutableRepository repository,
            Transaction tx,
            RskAddress siblingAuthority
    ) {}

    private SetCodeAuthorization withSignature(SetCodeAuthorization base, ECDSASignature signature) {
        return new SetCodeAuthorization(
                base.getChainId(), base.getAddress(), base.getNonceBytes(), signature);
    }

    @Test
    void wrongSignature_doesNotMutateAuthorityCodeOrNonce() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        ECDSASignature wrongMessageSignature = ECDSASignature.fromSignature(
                authorityKey.sign(HashUtil.keccak256(new byte[0]))
        );
        SetCodeAuthorization authorization = new SetCodeAuthorization(
                BigInteger.valueOf(constants.getChainId()),
                delegatedAddress,
                ZERO_NONCE.toByteArray(),
                wrongMessageSignature
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ZERO_NONCE);
        assertEquals(ONE_NONCE, repository.getNonce(sender));
        assertEquals(Coin.valueOf(2), repository.getBalance(receiver));
    }

    @Test
    void nonceMismatch_doesNotMutateAuthorityCodeOrNonce() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ONE_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ONE_NONCE);
        assertEquals(ONE_NONCE, repository.getNonce(sender));
        assertEquals(Coin.valueOf(2), repository.getBalance(receiver));
    }

    @Test
    void authorityWithArbitraryContractCode_remainsUnchangedOnChain() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, ARBITRARY_CONTRACT_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityStateUnchanged(repository, authorityAddress, ARBITRARY_CONTRACT_CODE, ZERO_NONCE);
        assertEquals(ONE_NONCE, repository.getNonce(sender));
    }

    @Test
    void authorityWithIndicatorCodeButNoDelegationAuthority_tupleIsSkipped() {
        MutableRepository repository = createRepository();

        byte[] lookalikeCode = DelegationCodeResolver.createDelegatedCode(createRandomAddress());
        repository.createAccount(authorityAddress);
        repository.setNonce(authorityAddress, ZERO_NONCE);
        repository.saveCode(authorityAddress, lookalikeCode);

        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        assertTrue(DelegationCodeResolver.isDelegatedCode(repository.getCode(authorityAddress)), "the authority code must be a well-formed indicator, so only the missing flag can skip the tuple");
        assertFalse(repository.hasDelegationAuthority(authorityAddress), "no authorization was ever signed for this authority");
        assertFalse(repository.isActiveDelegatedEOA(authorityAddress), "an indicator without the flag is not a delegated account");

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction(), "a skipped tuple must not fail the outer transaction");

        assertAuthorityStateUnchanged(repository, authorityAddress, lookalikeCode, ZERO_NONCE);
        assertFalse(repository.hasDelegationAuthority(authorityAddress), "a skipped tuple must not mark the authority as delegated");
        assertEquals(ONE_NONCE, repository.getNonce(sender));
    }

    @Test
    void secondTupleOfTheSameAuthority_isAcceptedOnTheDelegationWrittenByTheFirst() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        RskAddress secondDelegate = createRandomAddress();

        SetCodeAuthorization firstTuple = createValidAuthorizationTuple(delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey);
        SetCodeAuthorization secondTuple = createValidAuthorizationTuple(secondDelegate, ONE_NONCE, constants.getChainId(), authorityKey);

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                firstTuple,
                secondTuple
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityDelegatedTo(repository, authorityAddress, secondDelegate);
        assertEquals(BigInteger.valueOf(2), repository.getNonce(authorityAddress), "both tuples must have applied");
        assertTrue(repository.isActiveDelegatedEOA(authorityAddress));
    }


    @Test
    void authorityWhoseDelegationWasCleared_isAcceptedAndDelegatesAgain() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ONE_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        repository.saveCode(authorityAddress, DelegationCodeResolver.createDelegatedCode(createRandomAddress()));
        repository.initializeStorage(authorityAddress);
        repository.setDelegationAuthority(authorityAddress);
        repository.saveCode(authorityAddress, EMPTY_CODE);

        assertTrue(repository.isClearedDelegatedEOA(authorityAddress), "the authority must start as a cleared delegation");
        assertFalse(repository.isActiveDelegatedEOA(authorityAddress), "only the empty-code branch may accept it");

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ONE_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(BigInteger.TWO, repository.getNonce(authorityAddress));
        assertTrue(repository.isActiveDelegatedEOA(authorityAddress), "the authority must be delegated again");
    }


    @Test
    void firstTupleClearsAndSecondTupleDelegatesTheSameAuthority() {
        MutableRepository repository = createRepository();
        byte[] initialDelegation = DelegationCodeResolver.createDelegatedCode(createRandomAddress());
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, initialDelegation);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        assertTrue(repository.isActiveDelegatedEOA(authorityAddress), "the authority must start delegated");

        SetCodeAuthorization clearingTuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, ZERO_NONCE, constants.getChainId(), authorityKey);
        SetCodeAuthorization redelegatingTuple = createValidAuthorizationTuple(delegatedAddress, ONE_NONCE, constants.getChainId(), authorityKey);

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                clearingTuple,
                redelegatingTuple
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(BigInteger.TWO, repository.getNonce(authorityAddress), "both tuples must have applied");
        assertTrue(repository.isActiveDelegatedEOA(authorityAddress));
    }


    @Test
    void firstTupleDelegatesAndSecondTupleClearsTheSameAuthority() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);

        SetCodeAuthorization delegatingTuple = createValidAuthorizationTuple(delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey);
        SetCodeAuthorization clearingTuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, ONE_NONCE, constants.getChainId(), authorityKey);

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                delegatingTuple,
                clearingTuple
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        assertTrue(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());

        assertEquals(BigInteger.TWO, repository.getNonce(authorityAddress), "both tuples must have applied");
        assertEquals(0, repository.getCodeLength(authorityAddress), "the clearing tuple must have emptied the code");
        assertTrue(repository.isClearedDelegatedEOA(authorityAddress), "the flag must outlive the delegation it was written with");
        assertFalse(repository.isActiveDelegatedEOA(authorityAddress));
        assertTrue(repository.hasInitializedStorage(authorityAddress), "clearing must not remove the storage node");
    }

    // -------------------------------------------------------------------------
    // Sender code validation
    // -------------------------------------------------------------------------

    @Test
    void rejectsSenderWithArbitraryContractCode() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSenderWithCode(repository, ZERO_NONCE, 1_000_000, ARBITRARY_CONTRACT_CODE);
        prepareReceiver(repository);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );

        assertFalse(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());
        assertEquals(ZERO_NONCE, repository.getNonce(sender));
        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ZERO_NONCE);
    }

    @Test
    void acceptsSenderWithValidDelegatedCode() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        byte[] senderDelegation = DelegationCodeResolver.createDelegatedCode(delegatedAddress);
        fundSenderWithCode(repository, ZERO_NONCE, 1_000_000, senderDelegation);
        saveCode(repository, delegatedAddress, new byte[] {0x00});
        prepareReceiver(repository);
        mockAddressAsNotAPrecompiled(delegatedAddress);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        TransactionExecutor executor = newExecutorWithRealSignatureCache(tx, repository);
        assertTrue(executor.executeTransaction(), "Type 4 tx with delegated sender must execute");
        assertEquals(ONE_NONCE, repository.getNonce(sender));
        assertArrayEquals(senderDelegation, normalizeCode(repository.getCode(sender)));
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
    }

    /**
     * The delegation authority flag is never cleared, so an account that delegated and then cleared its
     * delegation keeps the flag with empty code. It is an ordinary EOA again and must still be able to send
     * type 4 transactions: a sender check based on isPlainEOA would lock it out permanently.
     */
    @Test
    void acceptsSenderWhoseDelegationWasCleared() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);

        // delegate, then clear: writeDelegation writes indicator plus flag, and clearing only resets the code
        repository.saveCode(sender, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        repository.initializeStorage(sender);
        repository.setDelegationAuthority(sender);
        repository.saveCode(sender, EMPTY_CODE);

        saveCode(repository, delegatedAddress, new byte[] {0x00});
        prepareReceiver(repository);
        mockAddressAsNotAPrecompiled(delegatedAddress);

        assertTrue(repository.hasDelegationAuthority(sender), "clearing must leave the flag behind");
        assertFalse(repository.isPlainEOA(sender), "the cleared sender is not a plain EOA for the taxonomy");

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);

        TransactionExecutor executor = newExecutorWithRealSignatureCache(tx, repository);
        assertTrue(executor.executeTransaction(), "a sender whose delegation was cleared must still execute");
        assertEquals(ONE_NONCE, repository.getNonce(sender));
        assertArrayEquals(EMPTY_CODE, normalizeCode(repository.getCode(sender)));
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
    }

    @Test
    void rejectsSenderWithDelegatedCodePrefixOnly() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSenderWithCode(repository, ZERO_NONCE, 1_000_000, DELEGATED_PREFIX_ONLY);
        prepareReceiver(repository);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );

        assertFalse(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());
        assertEquals(ZERO_NONCE, repository.getNonce(sender));
        assertArrayEquals(DELEGATED_PREFIX_ONLY, normalizeCode(repository.getCode(sender)));
    }

    @Test
    void rejectsSenderWithIndicatorCodeButNoDelegationAuthority() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);

        // planted directly instead of through fundSenderWithCode, which sets the flag for indicator code
        byte[] indicatorCode = DelegationCodeResolver.createDelegatedCode(delegatedAddress);
        repository.saveCode(sender, indicatorCode);
        prepareReceiver(repository);

        assertTrue(DelegationCodeResolver.isDelegatedCode(repository.getCode(sender)), "the sender code must be a well-formed indicator, so only the flag can reject it");
        assertFalse(repository.hasDelegationAuthority(sender), "no authorization was ever signed for this sender");

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );

        assertFalse(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());
        assertEquals(ZERO_NONCE, repository.getNonce(sender));
        assertArrayEquals(indicatorCode, normalizeCode(repository.getCode(sender)));
        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ZERO_NONCE);
    }

    @Test
    void rejectsSenderWithDelegationAuthorityButNonIndicatorCode() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);

        repository.saveCode(sender, DELEGATED_PREFIX_ONLY);
        repository.initializeStorage(sender);
        repository.setDelegationAuthority(sender);
        prepareReceiver(repository);

        assertTrue(repository.hasDelegationAuthority(sender), "the sender must carry the flag, so only its code can reject it");
        assertFalse(repository.isActiveDelegatedEOA(sender), "the flag over non-indicator code is not an active delegation");

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );

        assertFalse(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());
        assertEquals(ZERO_NONCE, repository.getNonce(sender));
        assertArrayEquals(DELEGATED_PREFIX_ONLY, normalizeCode(repository.getCode(sender)));
        assertAuthorityStateUnchanged(repository, authorityAddress, EMPTY_CODE, ZERO_NONCE);
    }

    @Test
    void rejectsSenderWithDelegatedCodeWrongLength() {
        MutableRepository repository = createRepository();
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSenderWithCode(repository, ZERO_NONCE, 1_000_000, DELEGATED_WRONG_LENGTH);
        prepareReceiver(repository);

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_DATA,
                authorization
        );

        assertFalse(newExecutorWithRealSignatureCache(tx, repository).executeTransaction());
        assertEquals(ZERO_NONCE, repository.getNonce(sender));
        assertArrayEquals(DELEGATED_WRONG_LENGTH, normalizeCode(repository.getCode(sender)));
    }

    @Test
    void nonType4TransactionDoesNotValidateSenderCode() {
        MutableRepository repository = createRepository();
        fundSenderWithCode(repository, ZERO_NONCE, 1_000_000, ARBITRARY_CONTRACT_CODE);
        prepareReceiver(repository);
        mockAddressAsNotAPrecompiled(receiver);

        Transaction legacyTx = Transaction.builder()
                .nonce(ZERO_NONCE)
                .gasLimit(BigInteger.valueOf(600_000))
                .gasPrice(Coin.valueOf(1))
                .receiveAddress(receiver)
                .value(Coin.ZERO)
                .data(EMPTY_DATA)
                .build();
        legacyTx.sign(senderKey.getPrivKeyBytes());

        mockSuccessfulProgramInvokeForAnyRepository(legacyTx);

        assertTrue(newExecutorWithRealSignatureCache(legacyTx, repository).executeTransaction());
        assertEquals(ONE_NONCE, repository.getNonce(sender));
        assertArrayEquals(ARBITRARY_CONTRACT_CODE, normalizeCode(repository.getCode(sender)));
    }

    // -------------------------------------------------------------------------
    // Gas and refund accounting (full VM)
    // -------------------------------------------------------------------------

    @Test
    void delegationRefundWhenAuthorityAlreadyDelegatedOnRealRepository() {
        MutableRepository repository = createRepository();
        RskAddress previousDelegate = createRandomAddress();
        byte[] existingDelegation = DelegationCodeResolver.createDelegatedCode(previousDelegate);

        prepareAuthority(repository, authorityAddress, ONE_NONCE, existingDelegation);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ONE_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_BYTE_ARRAY,
                authorization
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertEquals(DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund(),
                "Replacing existing delegation must refund PER_EMPTY_ACCOUNT_COST - PER_AUTH_BASE_COST");
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(BigInteger.valueOf(2), repository.getNonce(authorityAddress));
    }

    @Test
    void sameEmptyAuthorityTwiceInOneList_onlySecondTupleIsRefunded() {
        MutableRepository repository = createRepository();

        // EIP-161 empty authority: nonce 0, balance 0, no code.
        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        // First tuple clears the code (delegate to 0x0), so after it the authority still has
        // no code and no balance; only its bumped nonce makes it non-empty for the second tuple.
        SetCodeAuthorization clearingTuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );
        SetCodeAuthorization secondTuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                ONE_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_BYTE_ARRAY,
                clearingTuple,
                secondTuple
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertEquals(DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund(),
                "First tuple sees an empty authority (no refund); second sees nonce 1 (refund)");
        assertEquals(GasCost.TRANSACTION + 2 * GasCost.PER_EMPTY_ACCOUNT_COST - DELEGATION_REPLACEMENT_REFUND,
                new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact());
        assertArrayEquals(EMPTY_CODE, normalizeCode(repository.getCode(authorityAddress)), "Both tuples cleared the code");
        assertEquals(Coin.ZERO, repository.getBalance(authorityAddress));
        assertEquals(BigInteger.TWO, repository.getNonce(authorityAddress), "Both tuples applied");
    }

    @Test
    void exceptionalHalt_firstDelegationOfFundedEoa_refundSurvivesHalt() {
        MutableRepository repository = createRepository();

        // Funded EOA, no code, nonce 0: not EIP-161 empty, so its first delegation is refunded.
        repository.addBalance(authorityAddress, Coin.valueOf(1_000_000));
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, new byte[]{(byte) 0xfe}); // INVALID -> exceptional halt
        mockExecutionBlockForRealVm();

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey);

        long gasLimit = 600_000L;
        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, gasLimit, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY, authorization);

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertNotNull(executor.getResult().getException(), "INVALID must produce an exceptional halt");
        assertEquals(DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund(), "The authorization refund must survive the halt");
        assertEquals(gasLimit - DELEGATION_REPLACEMENT_REFUND, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact(), "A halt consumes the gas limit; only the authorization refund is given back");
        assertEquals(Coin.valueOf(gasLimit - DELEGATION_REPLACEMENT_REFUND), executor.getPaidFees());
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
    }

    @Test
    void legacyTransferToDelegatedDestination_cannotPayTheResolutionOutOfTheIntrinsicCostAlone() {
        MutableRepository repository = createRepository();

        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        mockExecutionBlockForRealVm();

        // Exactly the intrinsic cost: enough to be included, nothing left for the resolution
        long gasLimit = GasCost.TRANSACTION;
        Transaction legacyTx = legacyTransfer(gasLimit, 2);

        TransactionExecutor executor = newRealVmExecutor(legacyTx, repository);

        assertTrue(executor.executeTransaction());
        assertNotNull(executor.getResult().getException(), "the resolution comes out of the gas left after the intrinsic cost");
        assertTrue(executor.getExecutionError().startsWith(RESOLUTION_HALT), () -> "the executor must halt on the resolution, not anywhere else: " + executor.getExecutionError());
        String traceError = traceOf(executor, legacyTx).getError();
        assertTrue(traceError != null && traceError.contains(RESOLUTION_HALT), () -> "a halt must be traced as one, not as a plain transfer: " + traceError);
        assertEquals(gasLimit, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact(), "running out of gas consumes the limit");
        assertEquals(Coin.ZERO, repository.getBalance(receiver), "a transaction that halts out of gas transfers no value");
    }

    @Test
    void beforeActivation_aFlaggedIndicatorDestinationRunsItsOwnCode() {
        activationConfig = ActivationConfigsForTest.allBut(ConsensusRule.RSKIP545);
        when(config.getActivationConfig()).thenReturn(activationConfig);
        MutableRepository repository = createRepository();

        fundSender(repository, ZERO_NONCE, 1_000_000);
        // flag and indicator, as a genesis alloc can set them before RSKIP-545
        saveCode(repository, receiver, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        mockExecutionBlockForRealVm();

        Transaction legacyTx = legacyTransfer(GasCost.TRANSACTION, 2);
        TransactionExecutor executor = newRealVmExecutor(legacyTx, repository);

        assertTrue(executor.executeTransaction());
        // gas cannot tell the two apart: the 0xEF halt consumes the limit too
        assertTrue(executor.getExecutionError().contains("opcode[ef]"),
                () -> "before RSKIP-545 the indicator runs as code and nothing is resolved: " + executor.getExecutionError());
    }


    @Test
    void delegatedDestinationWithCode_haltsOnTheResolutionBeforeRunningTheDelegate() {
        MutableRepository repository = createRepository();

        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedAddress, SLOT_ZERO_COUNTER);
        saveCode(repository, receiver, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        mockExecutionBlockForRealVm();

        // Enough for the intrinsic cost, not for the resolution that comes right after it
        long gasLimit = GasCost.TRANSACTION + 300L;
        Transaction legacyTx = legacyTransfer(gasLimit, 2);

        TransactionExecutor executor = newRealVmExecutor(legacyTx, repository);

        assertTrue(executor.executeTransaction());
        assertNotNull(executor.getResult().getException(), "the resolution is charged before the delegate's code runs");
        assertTrue(executor.getExecutionError().startsWith(RESOLUTION_HALT), () -> "the executor must halt on the resolution, not inside the delegate: " + executor.getExecutionError());
        String traceError = traceOf(executor, legacyTx).getError();
        assertTrue(traceError != null && traceError.contains(RESOLUTION_HALT), () -> "a halt must be traced as one, not as a plain transfer: " + traceError);
        assertEquals(gasLimit, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact(), "halting out of gas consumes the limit");
        assertNull(repository.getStorageValue(receiver, DataWord.ZERO), "the delegate's code must not have run: the slot was never written");
        assertEquals(Coin.ZERO, repository.getBalance(receiver), "a transaction that halts out of gas transfers no value, delegate code or not");
    }

    @Test
    void type4HaltingOnTheResolution_keepsItsAuthorizationRefund() {
        MutableRepository repository = createRepository();

        // An authority that already carries a delegation is not empty, so authorizing it again is refunded
        prepareAuthority(repository, authorityAddress, ONE_NONCE,
                DelegationCodeResolver.createDelegatedCode(createRandomAddress()));
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedAddress, SLOT_ZERO_COUNTER);
        saveCode(repository, receiver, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        mockExecutionBlockForRealVm();

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                createRandomAddress(), ONE_NONCE, constants.getChainId(), authorityKey);

        // One authorization is charged PER_EMPTY_ACCOUNT_COST on top of the plain intrinsic cost
        long intrinsic = GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST;
        long gasLimit = intrinsic + 300L;

        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, gasLimit, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY, authorization);

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertNotNull(executor.getResult().getException(), "the resolution cannot be paid, so the transaction halts");
        assertTrue(executor.getExecutionError().startsWith(RESOLUTION_HALT),
                () -> "the executor must halt on the resolution, not inside the delegate: " + executor.getExecutionError());
        String traceError = traceOf(executor, tx).getError();
        assertTrue(traceError != null && traceError.contains(RESOLUTION_HALT),
                () -> "a halt must be traced as one, not as a plain transfer: " + traceError);
        assertNull(repository.getStorageValue(receiver, DataWord.ZERO),
                "the delegate's code must not have run: the slot was never written");
        assertEquals(BigInteger.TWO, repository.getNonce(authorityAddress),
                "the authorization list is applied whatever the execution does");
        assertEquals(DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund(),
                "the authorization refund must survive the halt");
        assertEquals(gasLimit - DELEGATION_REPLACEMENT_REFUND,
                new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact(),
                "the halt consumes the limit, less the authorization refund that survives it");
    }


    @Test
    void delegationResolutionIsChargedForDelegatedDestinationAndDelegatedCallTarget() {
        MutableRepository repository = createRepository();
        RskAddress delegatedCallTarget = createRandomAddress();
        RskAddress missingDelegate = createRandomAddress();

        // PUSH1 0 x5 (outSize, outOffs, inSize, inOffs, value), PUSH20 delegatedCallTarget, PUSH2 0xffff, CALL, STOP
        byte[] callDelegatedTarget = Hex.decode("6000600060006000600073" + delegatedCallTarget.toHexString() + "61fffff100");
        long delegateExecutionGas = 5 * GasCost.FASTESTSTEP + GasCost.FASTESTSTEP + GasCost.FASTESTSTEP + GasCost.CALL;

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        saveCode(repository, delegatedAddress, callDelegatedTarget);
        saveCode(repository, delegatedCallTarget, DelegationCodeResolver.createDelegatedCode(missingDelegate));
        mockExecutionBlockForRealVm();

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                createRandomAddress(), ZERO_NONCE, constants.getChainId(), authorityKey);

        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, 600_000, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY, authorization);

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertNull(executor.getResult().getException(), "both resolutions are paid, so nothing halts");

        long expectedGasUsed = intrinsicGasCost(tx)
                + 700      // the delegated destination
                + delegateExecutionGas
                + 700;     // the delegated target of the inner CALL
        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - expectedGasUsed);
    }

    private static SummarizedProgramTrace traceOf(TransactionExecutor executor, Transaction tx) {
        ProgramTraceProcessor traceProcessor = new ProgramTraceProcessor();
        executor.extractTrace(traceProcessor);
        return (SummarizedProgramTrace) traceProcessor.getProgramTrace(tx.getHash());
    }

    private Transaction legacyTransfer(long gasLimit, long value) {
        Transaction tx = Transaction.builder()
                .nonce(ZERO_NONCE)
                .gasLimit(BigInteger.valueOf(gasLimit))
                .gasPrice(Coin.valueOf(1))
                .receiveAddress(receiver)
                .value(Coin.valueOf(value))
                .data(EMPTY_DATA)
                .build();
        tx.sign(senderKey.getPrivKeyBytes());
        return tx;
    }

    @Test
    void invalidTupleNonce_onFundedAuthority_isNotRefunded() {
        assertInvalidTupleOnFundedAuthorityIsNotRefunded(createValidAuthorizationTuple(
                delegatedAddress, ONE_NONCE, constants.getChainId(), authorityKey));
    }

    @Test
    void invalidTupleChainId_onFundedAuthority_isNotRefunded() {
        byte wrongChainId = (byte) (constants.getChainId() + 1);
        assertInvalidTupleOnFundedAuthorityIsNotRefunded(createValidAuthorizationTuple(
                delegatedAddress, ZERO_NONCE, wrongChainId, authorityKey));
    }

    private void assertInvalidTupleOnFundedAuthorityIsNotRefunded(SetCodeAuthorization invalidTuple) {
        MutableRepository repository = createRepository();

        repository.addBalance(authorityAddress, Coin.valueOf(1_000_000));
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, 600_000, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY, invalidTuple);

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertEquals(0L, executor.getResult().getDeductedRefund(), "A skipped tuple must not be refunded, even when its authority is funded");
        assertEquals(GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact());
        assertArrayEquals(EMPTY_CODE, normalizeCode(repository.getCode(authorityAddress)));
        assertEquals(ZERO_NONCE, repository.getNonce(authorityAddress));
    }

    @Test
    void selfAuthorization_senderDrainedToZeroBalanceByGasPurchase_isRefunded() {
        MutableRepository repository = createRepository();

        long gasLimit = 100_000L;
        // Exactly gasLimit * gasPrice: buying the gas leaves the sender with balance 0 and no code,
        // so only its bumped nonce keeps it from being EIP-161 empty when the tuple runs.
        fundSender(repository, ZERO_NONCE, gasLimit);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        SetCodeAuthorization selfAuthorization = createValidAuthorizationTuple(
                delegatedAddress, ONE_NONCE, constants.getChainId(), senderKey);

        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, gasLimit, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY, selfAuthorization);

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        long expectedGasUsed = GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST - DELEGATION_REPLACEMENT_REFUND;
        assertEquals(DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund());
        assertEquals(expectedGasUsed, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact());
        assertEquals(Coin.valueOf(gasLimit - expectedGasUsed), repository.getBalance(sender), "Unused and refunded gas is returned to the sender");
        assertAuthorityDelegatedTo(repository, sender, delegatedAddress);
        assertEquals(BigInteger.TWO, repository.getNonce(sender));
    }

    @Test
    void mixedAuthorities_onlyNonEmptyOnesAreRefunded() {
        MutableRepository repository = createRepository();

        ECKey fundedKey = new ECKey();
        RskAddress funded = new RskAddress(fundedKey.getAddress());
        ECKey delegatedKey = new ECKey();
        RskAddress alreadyDelegated = new RskAddress(delegatedKey.getAddress());

        // authorityAddress is absent (empty); funded has balance only; alreadyDelegated has code.
        repository.addBalance(funded, Coin.valueOf(1_000_000));
        prepareAuthority(repository, alreadyDelegated, ONE_NONCE, DelegationCodeResolver.createDelegatedCode(createRandomAddress()));
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        Transaction tx = createSignedType4Transaction(
                senderKey, constants.getChainId(), ZERO_NONCE, 600_000, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY,
                createValidAuthorizationTuple(delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey),
                createValidAuthorizationTuple(delegatedAddress, ZERO_NONCE, constants.getChainId(), fundedKey),
                createValidAuthorizationTuple(delegatedAddress, ONE_NONCE, constants.getChainId(), delegatedKey));

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertEquals(2 * DELEGATION_REPLACEMENT_REFUND, executor.getResult().getDeductedRefund(), "Only the funded and the already delegated authorities are refunded");
        assertEquals(GasCost.TRANSACTION + 3 * GasCost.PER_EMPTY_ACCOUNT_COST - 2 * DELEGATION_REPLACEMENT_REFUND, new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact());
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertAuthorityDelegatedTo(repository, funded, delegatedAddress);
        assertAuthorityDelegatedTo(repository, alreadyDelegated, delegatedAddress);
    }

    /**
     * a 0-value transfer to a new address leaves an account with nonce 0, balance 0 and no code in the trie. Such an authority
     * exists but is EIP-161 empty, and RSKIP-545 defines "not empty" by EIP-161, not by existence, so its delegation is charged the full PER_EMPTY_ACCOUNT_COST.
     */
    @Test
    void authorityCreatedByZeroValueTransfer_existsButIsEip161Empty_isNotRefunded() {
        MutableRepository repository = createRepository();
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        Transaction zeroValueTransfer = Transaction.builder()
                .nonce(ZERO_NONCE)
                .gasLimit(BigInteger.valueOf(100_000))
                .gasPrice(Coin.valueOf(1))
                .receiveAddress(authorityAddress)
                .value(Coin.ZERO)
                .data(EMPTY_DATA)
                .build();
        zeroValueTransfer.sign(senderKey.getPrivKeyBytes());

        assertFalse(repository.isExist(authorityAddress));
        assertTrue(newRealVmExecutor(zeroValueTransfer, repository).executeTransaction());

        assertTrue(repository.isExist(authorityAddress), "The 0-value transfer must leave the account in the trie");
        assertEquals(ZERO_NONCE, repository.getNonce(authorityAddress));
        assertEquals(Coin.ZERO, repository.getBalance(authorityAddress));
        assertArrayEquals(EMPTY_CODE, normalizeCode(repository.getCode(authorityAddress)));

        Transaction type4 = createSignedType4Transaction(
                senderKey, constants.getChainId(), ONE_NONCE, 600_000, 1, 1,
                receiver, 0, EMPTY_BYTE_ARRAY,
                createValidAuthorizationTuple(delegatedAddress, ZERO_NONCE, constants.getChainId(), authorityKey));

        TransactionExecutor executor = newRealVmExecutor(type4, repository);

        assertTrue(executor.executeTransaction());
        assertEquals(0L, executor.getResult().getDeductedRefund(),
                "An existing but EIP-161 empty authority is charged as a new account");
        assertEquals(GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST,
                new BigInteger(1, executor.getReceipt().getGasUsed()).longValueExact());
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
    }

    @Test
    void duplicateAuthorizationTuple_chargesUpfrontCostOnRealRepository() {
        MutableRepository repository = createRepository();

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        SetCodeAuthorization authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_BYTE_ARRAY,
                authorization,
                authorization
        );

        long expectedIntrinsic = GasCost.TRANSACTION + 2 * GasCost.PER_EMPTY_ACCOUNT_COST;
        assertEquals(expectedIntrinsic, intrinsicGasCost(tx),
                "Duplicate tuples must each incur PER_EMPTY_ACCOUNT_COST in transactionCost()");

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(ONE_NONCE, repository.getNonce(authorityAddress),
                "Second duplicate tuple must be skipped after first increments authority nonce");
    }

    @Test
    void invalidOnlyAuthorizationStillChargesUpfrontCostOnRealRepository() {
        MutableRepository repository = createRepository();

        prepareAuthority(repository, authorityAddress, ONE_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        SetCodeAuthorization invalidAuthorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_BYTE_ARRAY,
                invalidAuthorization
        );

        assertEquals(GasCost.TRANSACTION + GasCost.PER_EMPTY_ACCOUNT_COST, intrinsicGasCost(tx),
                "Invalid tuple still incurs upfront PER_EMPTY_ACCOUNT_COST in transactionCost()");

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertArrayEquals(EMPTY_BYTE_ARRAY, normalizeCode(repository.getCode(authorityAddress)));
        assertEquals(ONE_NONCE, repository.getNonce(authorityAddress));
        assertEquals(ONE_NONCE, repository.getNonce(sender),
                "Outer transaction must still execute despite invalid authorization");
    }

    /**
     * High-{@code s} must be skipped per tuple without sinking the transaction, so a following
     * valid authorization still applies. Pins that low-{@code s} is enforced at execution, not
     * decode time — otherwise this payload could not be constructed as a type-4 transaction.
     */
    @Test
    void highSAuthorizationIsSkippedAndFollowingValidAuthorizationIsApplied() {
        MutableRepository repository = createRepository();

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        prepareReceiver(repository);
        mockExecutionBlockForRealVm();

        RskAddress highSDelegate = createRandomAddress();
        SetCodeAuthorization highSAuthorization = Rskip545TestSupport.createHighSAuthorization(
                authorityKey,
                highSDelegate,
                ZERO_NONCE,
                constants.getChainId()
        );
        SetCodeAuthorization validAuthorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                0,
                EMPTY_BYTE_ARRAY,
                highSAuthorization,
                validAuthorization
        );

        assertEquals(GasCost.TRANSACTION + 2 * GasCost.PER_EMPTY_ACCOUNT_COST, intrinsicGasCost(tx));

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction(),
                "Outer transaction must still execute when a high-s authorization is skipped");
        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(ONE_NONCE, repository.getNonce(authorityAddress),
                "Only the valid second tuple may bump the authority nonce");
        assertEquals(ONE_NONCE, repository.getNonce(sender));
    }

    // -------------------------------------------------------------------------
    // Delegated execution context (full VM)
    // -------------------------------------------------------------------------

    @Test
    void executesInAuthorityContextOnRealRepository() {
        MutableRepository repository = createRepository();
        RskAddress delegatedReceiver = receiver;
        RskAddress delegate = delegatedAddress;

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedReceiver, DelegationCodeResolver.createDelegatedCode(delegate));
        saveCode(repository, delegate, DELEGATION_CONTEXT_PROBE);
        mockExecutionBlockForRealVm();

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                delegatedReceiver,
                0,
                EMPTY_BYTE_ARRAY,
                authorization
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction(), "Type 4 call to delegated receiver must succeed");
        assertNull(executor.getResult().getException(), "Delegate probe must execute without VM error");

        assertEquals(DataWord.valueOf(0x42), repository.getStorageValue(delegatedReceiver, DataWord.ZERO),
                "Storage writes from delegate code must persist on the delegating receiver account");
        assertEquals(DataWord.valueOf(delegatedReceiver.getBytes()),
                repository.getStorageValue(delegatedReceiver, DataWord.valueOf(1)),
                "ADDRESS opcode must resolve to the delegating receiver, not the delegate contract");
        assertAuthorityDelegatedTo(repository, authorityAddress, authorization.getAddress());
    }


    @Test
    void senderDelegatingToItselfInTheSameTransaction_runsTheDelegateCode() {
        MutableRepository repository = createRepository();
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedAddress, DELEGATION_CONTEXT_PROBE);
        mockExecutionBlockForRealVm();

        assertTrue(repository.isPlainEOA(sender), "the sender check must see a plain EOA, before any tuple applies");

        // self sponsored: execute() bumps the sender nonce before the tuples, so the tuple signs for nonce + 1
        SetCodeAuthorization selfAuthorization = createValidAuthorizationTuple(
                delegatedAddress,
                ONE_NONCE,
                constants.getChainId(),
                senderKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                sender,
                0,
                EMPTY_BYTE_ARRAY,
                selfAuthorization
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction(), "a plain EOA must be able to sponsor its own delegation");
        assertNull(executor.getResult().getException(), "the delegate probe must execute without VM error");

        assertTrue(repository.isActiveDelegatedEOA(sender), "the tuple must have installed the delegation");
        assertEquals(DataWord.valueOf(0x42), repository.getStorageValue(sender, DataWord.ZERO), "the delegate code must run in the same transaction that installed the delegation");
        assertEquals(DataWord.valueOf(sender.getBytes()), repository.getStorageValue(sender, DataWord.valueOf(1)), "ADDRESS must resolve to the sender, not to the delegate contract");
        assertEquals(BigInteger.TWO, repository.getNonce(sender), "one bump for the transaction, one for its own tuple");
    }


    @Test
    void senderClearingItsOwnDelegationInTheSameTransaction_runsNoCode() {
        MutableRepository repository = createRepository();
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedAddress, DELEGATION_CONTEXT_PROBE);

        repository.saveCode(sender, DelegationCodeResolver.createDelegatedCode(delegatedAddress));
        repository.initializeStorage(sender);
        repository.setDelegationAuthority(sender);
        mockExecutionBlockForRealVm();

        assertTrue(repository.isActiveDelegatedEOA(sender), "the sender check must see an active delegation");

        SetCodeAuthorization clearingTuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                ONE_NONCE,
                constants.getChainId(),
                senderKey
        );

        Transaction tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                sender,
                0,
                EMPTY_BYTE_ARRAY,
                clearingTuple
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertNull(executor.getResult().getException());

        assertTrue(repository.isClearedDelegatedEOA(sender), "the sender must end the transaction cleared");
        assertEquals(0, repository.getCodeLength(sender));
        assertNull(repository.getStorageValue(sender, DataWord.ZERO), "the delegate probe must not run: the tuple emptied the code before call()");
        assertEquals(BigInteger.TWO, repository.getNonce(sender), "one bump for the transaction, one for its own tuple");
    }

    @Test
    void delegateAccountRemainsUnchangedOnRealRepository() {
        MutableRepository repository = createRepository();
        RskAddress delegatedReceiver = receiver;
        RskAddress delegate = delegatedAddress;

        byte[] delegateCodeBefore = DELEGATION_CONTEXT_PROBE;
        BigInteger delegateNonceBefore = BigInteger.valueOf(7);
        Coin delegateBalanceBefore = Coin.valueOf(12_345);
        DataWord delegateStorageKey = DataWord.valueOf(99);
        DataWord delegateStorageBefore = DataWord.valueOf(0xAB);

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegatedReceiver, DelegationCodeResolver.createDelegatedCode(delegate));
        repository.createAccount(delegate);
        repository.saveCode(delegate, delegateCodeBefore);
        repository.setNonce(delegate, delegateNonceBefore);
        repository.addBalance(delegate, delegateBalanceBefore);
        repository.addStorageRow(delegate, delegateStorageKey, delegateStorageBefore);
        mockExecutionBlockForRealVm();

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                delegatedReceiver,
                0,
                EMPTY_BYTE_ARRAY,
                authorization
        );

        TransactionExecutor executor = newRealVmExecutor(tx, repository);

        assertTrue(executor.executeTransaction());
        assertNull(executor.getResult().getException());

        assertEquals(DataWord.valueOf(0x42), repository.getStorageValue(delegatedReceiver, DataWord.ZERO),
                "Delegator storage must reflect delegate bytecode execution");
        assertArrayEquals(delegateCodeBefore, repository.getCode(delegate),
                "Delegate bytecode must remain unchanged");
        assertEquals(delegateNonceBefore, repository.getNonce(delegate),
                "Delegate nonce must remain unchanged");
        assertEquals(delegateBalanceBefore, repository.getBalance(delegate),
                "Delegate balance must remain unchanged");
        assertEquals(delegateStorageBefore, repository.getStorageValue(delegate, delegateStorageKey),
                "Delegate storage trie must remain unchanged");
    }

    // -------------------------------------------------------------------------
    // Authorization, delegation resolution, and precompile behavior (mocked outer VM)
    // -------------------------------------------------------------------------

    @Test
    void type4TransactionReceiverIsAuthorityUsesUpdatedDelegatedCodeForExecutionWithRealRepository() {
        MutableRepository repository = createRepository();

        RskAddress delegate = delegatedAddress;
        byte[] delegateCode = new byte[] { 0x00 }; // STOP

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, delegate, delegateCode);

        mockAddressAsNotAPrecompiled(authorityAddress);
        mockAddressAsNotAPrecompiled(delegate);

        var authorization = createValidAuthorizationTuple(
                delegate,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                authorityAddress,
                2,
                EMPTY_DATA,
                authorization
        );

        mockSuccessfulProgramInvokeForAnyRepository(tx);

        var txExecutor = newExecutor(tx, repository);

        assertTrue(txExecutor.executeTransaction());

        verify(programInvokeFactory).createProgramInvoke(
                eq(tx),
                eq(txIndex),
                eq(executionBlock),
                any(),
                eq(blockStore),
                any(SignatureCache.class)
        );


        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - 46_000 - GasCost.DELEGATION_RESOLUTION_COST - 2);
        assertAuthorityDelegatedTo(repository, authorityAddress, delegate);
        assertValueTransferredToReceiver(repository, authorityAddress, 2);
        assertTransactionCostCharged(tx, GasCost.PER_EMPTY_ACCOUNT_COST);
    }

    @Test
    void type4TransactionToAccountDelegatedToPrecompileExecutesEmptyCodeAndDoesNotCallPrecompileWithRealRepository()
            throws VMException {
        MutableRepository repository = createRepository();

        var precompile = mock(PrecompiledContracts.PrecompiledContract.class);

        byte[] receiverDelegationCode = DelegationCodeResolver.createDelegatedCode(PrecompiledContracts.REMASC_ADDR);

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, receiverDelegationCode);

        mockAddressAsNotAPrecompiled(receiver);

        when(precompiledContracts.getContractForAddress(
                any(ActivationConfig.ForBlock.class),
                eq(DataWord.valueOf(PrecompiledContracts.REMASC_ADDR.getBytes()))
        )).thenReturn(precompile);

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );

        var txExecutor = newExecutor(tx, repository);

        assertTrue(txExecutor.executeTransaction());

        verify(precompile, never()).init(any());
        verify(precompile, never()).getGasForData(any());
        verify(precompile, never()).execute(any());

        verify(programInvokeFactory, never()).createProgramInvoke(
                any(),
                anyInt(),
                any(),
                any(),
                any(),
                any()
        );

        assertEquals(EMPTY_BYTE_ARRAY, txExecutor.getResult().getHReturn());

        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - 46_000 - GasCost.DELEGATION_RESOLUTION_COST - 2);
        assertAuthorityDelegatedTo(repository, authorityAddress, authorization.getAddress());
        assertValueTransferredToReceiver(repository, receiver, 2);
        assertTransactionCostCharged(tx, GasCost.PER_EMPTY_ACCOUNT_COST);
    }

    @Test
    void type4TransactionToDelegatedAccountResolvesDelegationOnlyOnceWithRealRepository() {
        MutableRepository repository = createRepository();

        var bob = createRandomAddress();
        var charlie = createRandomAddress();

        byte[] receiverDelegationCode = DelegationCodeResolver.createDelegatedCode(bob);
        byte[] bobDelegationCode = DelegationCodeResolver.createDelegatedCode(charlie);

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, receiverDelegationCode);
        saveCode(repository, bob, bobDelegationCode);

        mockAddressAsNotAPrecompiled(receiver);
        mockAddressAsNotAPrecompiled(bob);
        mockAddressAsNotAPrecompiled(charlie);

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );

        mockSuccessfulProgramInvokeForAnyRepository(tx);

        var txExecutor = newExecutor(tx, repository);

        assertTrue(txExecutor.executeTransaction());

        verify(programInvokeFactory).createProgramInvoke(
                eq(tx),
                eq(txIndex),
                eq(executionBlock),
                any(),
                eq(blockStore),
                any(SignatureCache.class)
        );

        assertNotNull(txExecutor.getResult().getException());
        assertTrue(txExecutor.getResult().getException().getMessage().contains("opcode[ef]"));

        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - 600_000);
        assertAuthorityDelegatedTo(repository, authorityAddress, authorization.getAddress());
        assertTransactionCostCharged(tx, GasCost.PER_EMPTY_ACCOUNT_COST);
    }

    @Test
    void type4TransactionToDelegatedAccountLoadsDelegateCodeForExecutionWithRealRepository() {
        MutableRepository repository = createRepository();
        byte[] receiverDelegationCode = DelegationCodeResolver.createDelegatedCode(delegatedAddress);
        byte[] delegateCode = new byte[] { 0x00 }; // STOP

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);
        saveCode(repository, receiver, receiverDelegationCode);
        saveCode(repository, delegatedAddress, delegateCode);

        mockAddressAsNotAPrecompiled(receiver);
        mockAddressAsNotAPrecompiled(delegatedAddress);

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );
        mockSuccessfulProgramInvokeForAnyRepository(tx);
        var txExecutor = newExecutor(tx, repository);
        assertTrue(txExecutor.executeTransaction());

        verify(programInvokeFactory).createProgramInvoke(
                eq(tx),
                eq(txIndex),
                eq(executionBlock),
                any(),
                eq(blockStore),
                any(SignatureCache.class)
        );

        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - 46_000 - GasCost.DELEGATION_RESOLUTION_COST - 2);
        assertAuthorityDelegatedTo(repository, authorityAddress, authorization.getAddress());
        assertValueTransferredToReceiver(repository, receiver, 2);
        assertTransactionCostCharged(tx, GasCost.PER_EMPTY_ACCOUNT_COST);
    }

    @Test
    void outerPrecompileFailurePreservesAuthorizationOnRealRepository() throws VMException {
        MutableRepository repository = createRepository();

        var precompile = mock(PrecompiledContracts.PrecompiledContract.class);

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);

        when(precompiledContracts.getContractForAddress(
                any(ActivationConfig.ForBlock.class),
                eq(DataWord.valueOf(receiver.getBytes()))
        )).thenReturn(precompile);

        when(precompile.getGasForData(any())).thenReturn(1L);
        when(precompile.execute(any())).thenThrow(new RuntimeException("outer tx precompiled failure"));

        var authorization = createValidAuthorizationTuple(
                delegatedAddress,
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );

        var txExecutor = newExecutor(tx, repository);

        assertTrue(txExecutor.executeTransaction());
        assertNotNull(txExecutor.getResult().getException(),
                "Outer precompile failure must surface as a transaction exception");

        assertAuthorityDelegatedTo(repository, authorityAddress, delegatedAddress);
        assertEquals(ONE_NONCE, repository.getNonce(authorityAddress),
                "Processed authorization must commit authority nonce despite outer failure");
        assertEquals(Coin.ZERO, repository.getBalance(receiver),
                "Value transfer must not occur when outer execution fails");
        assertEquals(ONE_NONCE, repository.getNonce(sender));
    }

    @Test
    void type4TransactionDirectlyToPrecompileKeepsCurrentPrecompileBehaviorWithRealRepository()
            throws VMException {
        MutableRepository repository = createRepository();

        var precompile = mock(PrecompiledContracts.PrecompiledContract.class);
        byte[] precompileOutput = new byte[] { 0x01, 0x02 };

        prepareAuthority(repository, authorityAddress, ZERO_NONCE, EMPTY_CODE);
        fundSender(repository, ZERO_NONCE, 1_000_000);

        when(precompiledContracts.getContractForAddress(
                any(ActivationConfig.ForBlock.class),
                eq(DataWord.valueOf(receiver.getBytes()))
        )).thenReturn(precompile);

        when(precompile.getGasForData(any())).thenReturn(1L);
        when(precompile.execute(any())).thenReturn(precompileOutput);
        when(precompile.getSubtraces()).thenReturn(List.of());

        var authorization = createValidAuthorizationTuple(
                createRandomAddress(),
                ZERO_NONCE,
                constants.getChainId(),
                authorityKey
        );

        var tx = createSignedType4Transaction(
                senderKey,
                constants.getChainId(),
                ZERO_NONCE,
                600_000,
                1,
                1,
                receiver,
                2,
                EMPTY_DATA,
                authorization
        );

        var txExecutor = newExecutor(tx, repository);

        assertTrue(txExecutor.executeTransaction());

        verify(precompile).init(any());
        verify(precompile).getGasForData(EMPTY_DATA);
        verify(precompile).execute(EMPTY_DATA);

        verify(programInvokeFactory, never()).createProgramInvoke(
                any(),
                anyInt(),
                any(),
                any(),
                any(),
                any()
        );

        assertEquals(precompileOutput, txExecutor.getResult().getHReturn());

        assertSenderNonceAndFinalBalance(repository, ONE_NONCE, 1_000_000 - 46_001 - 2);
        assertAuthorityDelegatedTo(repository, authorityAddress, authorization.getAddress());
        assertValueTransferredToReceiver(repository, receiver, 2);
        assertTransactionCostCharged(tx, GasCost.PER_EMPTY_ACCOUNT_COST);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private TransactionExecutor newExecutorWithRealSignatureCache(Transaction tx, Repository repository) {
        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        TransactionExecutorFactory factory = new TransactionExecutorFactory(
                config,
                blockStore,
                receiptStore,
                blockFactory,
                programInvokeFactory,
                precompiledContracts,
                signatureCache
        );
        return factory.newInstance(
                tx,
                txIndex,
                executionBlock.getCoinbase(),
                repository,
                executionBlock,
                0L
        );
    }

    private TransactionExecutor newRealVmExecutor(Transaction tx, Repository repository) {
        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                new RepositoryBtcBlockStoreWithCache.Factory(
                        config.getNetworkConstants().getBridgeConstants().getBtcParams()),
                config.getNetworkConstants().getBridgeConstants(),
                config.getActivationConfig(),
                signatureCache
        );
        TransactionExecutorFactory factory = new TransactionExecutorFactory(
                config,
                blockStore,
                receiptStore,
                new BlockFactory(config.getActivationConfig()),
                new ProgramInvokeFactoryImpl(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                signatureCache
        );
        return factory.newInstance(
                tx,
                txIndex,
                executionBlock.getCoinbase(),
                repository,
                executionBlock,
                0L
        );
    }

    private void mockExecutionBlockForRealVm() {
        when(executionBlock.getParentHash()).thenReturn(Keccak256.ZERO_HASH);
        when(executionBlock.getCoinbase()).thenReturn(RskAddress.nullAddress());
        when(executionBlock.getTimestamp()).thenReturn(1L);
        when(executionBlock.getDifficulty()).thenReturn(new BlockDifficulty(BigInteger.ONE));
        when(executionBlock.getMinimumGasPrice()).thenReturn(Coin.ZERO);
    }

    private long intrinsicGasCost(Transaction tx) {
        return tx.transactionCost(
                constants,
                activationConfig.forBlock(executionBlock.getNumber()),
                new BlockTxSignatureCache(new ReceivedTxSignatureCache())
        );
    }

    private MutableRepository createRepository() {
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        MutableTrieImpl mutableTrie = new MutableTrieImpl(trieStore, new Trie(trieStore));
        return new MutableRepository(mutableTrie);
    }

    private void fundSender(MutableRepository repository, BigInteger nonce, long balance) {
        repository.createAccount(sender);
        repository.addBalance(sender, Coin.valueOf(balance));
        repository.setNonce(sender, nonce);
    }

    private void fundSenderWithCode(MutableRepository repository, BigInteger nonce, long balance, byte[] code) {
        fundSender(repository, nonce, balance);
        repository.saveCode(sender, code);
        markDelegationAuthorityIfDelegated(repository, sender, code);
    }

    private void saveCode(MutableRepository repository, RskAddress address, byte[] code) {
        repository.createAccount(address);
        repository.saveCode(address, code);
        markDelegationAuthorityIfDelegated(repository, address, code);
    }

    private void markDelegationAuthorityIfDelegated(MutableRepository repository, RskAddress address, byte[] code) {
        if (DelegationCodeResolver.isDelegatedCode(code)) {
            repository.initializeStorage(address);
            repository.setDelegationAuthority(address);
        }
    }

    private void prepareReceiver(MutableRepository repository) {
        repository.createAccount(receiver);
    }

    private void prepareAuthority(MutableRepository repository, RskAddress authority, BigInteger nonce, byte[] code) {
        repository.createAccount(authority);
        repository.setNonce(authority, nonce);
        repository.saveCode(authority, code);
        markDelegationAuthorityIfDelegated(repository, authority, code);
    }

    private void assertAuthorityStateUnchanged(
            MutableRepository repository,
            RskAddress authority,
            byte[] expectedCode,
            BigInteger expectedNonce
    ) {
        assertArrayEquals(normalizeCode(expectedCode), normalizeCode(repository.getCode(authority)),
                "Authority code must remain unchanged after invalid authorization");
        assertEquals(expectedNonce, repository.getNonce(authority),
                "Authority nonce must remain unchanged after invalid authorization");
    }

    private static byte[] normalizeCode(byte[] code) {
        return code == null ? EMPTY_BYTE_ARRAY : code;
    }

    private void assertSenderNonceAndFinalBalance(MutableRepository repository, BigInteger newNonce, long finalBalance) {
        assertEquals(newNonce, repository.getNonce(sender));
        assertEquals(Coin.valueOf(finalBalance), repository.getBalance(sender));
    }

    private void assertAuthorityDelegatedTo(
            MutableRepository repository,
            RskAddress authority,
            RskAddress delegatedTarget
    ) {
        byte[] expected = DelegationCodeResolver.createDelegatedCode(delegatedTarget);
        assertArrayEquals(expected, repository.getCode(authority));
    }

    private void assertValueTransferredToReceiver(MutableRepository repository, RskAddress receiverAddress, long value) {
        assertEquals(Coin.valueOf(value), repository.getBalance(receiverAddress));
    }

    private void assertTransactionCostCharged(Transaction tx, long expectedAuthorizationCost) {
        assertTrue(tx.transactionCost(
                constants,
                activationConfig.forBlock(executionBlock.getNumber()),
                new BlockTxSignatureCache(new ReceivedTxSignatureCache())
        ) >= expectedAuthorizationCost);
    }

    private ProgramInvoke mockSuccessfulProgramInvokeForAnyRepository(Transaction tx) {
        ProgramInvoke programInvoke = mock(ProgramInvoke.class);

        when(programInvokeFactory.createProgramInvoke(
                eq(tx),
                eq(txIndex),
                eq(executionBlock),
                any(),
                eq(blockStore),
                any(SignatureCache.class)
        )).thenReturn(programInvoke);

        when(programInvoke.getOwnerAddress())
                .thenReturn(DataWord.valueOf(tx.getReceiveAddress().getBytes()));

        when(programInvoke.getCallerAddress())
                .thenReturn(DataWord.valueOf(sender.getBytes()));

        when(programInvoke.getBalance())
                .thenReturn(DataWord.ZERO);

        when(programInvoke.getCallValue())
                .thenReturn(DataWord.valueOf(tx.getValue().getBytes()));

        when(programInvoke.getDataSize())
                .thenReturn(DataWord.valueOf(tx.getData().length));

        when(programInvoke.getGas())
                .thenReturn(GasCost.toGas(tx.getGasLimit()));

        return programInvoke;
    }
}
