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

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import org.bouncycastle.util.BigIntegers;
import org.ethereum.config.Constants;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.Repository;
import org.ethereum.core.SetCodeAuthorizationTransactionExecutor;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.util.RLP;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.stream.Stream;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static org.ethereum.config.Constants.MAINNET_CHAIN_ID;
import static org.ethereum.config.Constants.REGTEST_CHAIN_ID;
import static org.ethereum.config.Constants.TESTNET2_CHAIN_ID;
import static org.ethereum.config.Constants.TESTNET_CHAIN_ID;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;


 class SetCodeAuthorizationTransactionExecutorTest {

    private static final BigInteger ZERO_CHAIN_ID = ZERO;
    private static final BigInteger NONCE_ONE_VALUE = ONE;
    private static final byte[] NONCE_ONE = NONCE_ONE_VALUE.toByteArray();
    private static final byte[] EMPTY_CODE =  new byte[0];
    private static final BigInteger SECP256K1N_HALF = Constants.getSECP256K1N().divide(BigInteger.valueOf(2));
    private static final BigInteger R_WITHOUT_CURVE_POINT = BigInteger.valueOf(5);

    private Repository repository;
    private SetCodeAuthorizationTransactionExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new SetCodeAuthorizationTransactionExecutor();
        repository = mock(Repository.class);
        when(repository.getBalance(any())).thenReturn(Coin.ZERO);
    }

    @Test
    void isDelegatedCode_shouldReturnTrue_whenCodeHasCorrectPrefixAndLength() {
        byte[] code = new byte[23];
        code[0] = (byte) 0xef;
        code[1] = 0x01;
        code[2] = 0x00;

        assertTrue(DelegationCodeResolver.isDelegatedCode(code));
    }

    @Test
    void isDelegatedCode_shouldReturnFalse_whenCodeIsNull() {
        assertFalse(DelegationCodeResolver.isDelegatedCode(null));
    }

    @Test
    void isDelegatedCode_shouldReturnFalse_whenLengthIsInvalid() {
        assertFalse(DelegationCodeResolver.isDelegatedCode(new byte[10]));
    }

    @Test
    void isDelegatedCode_shouldReturnFalse_whenPrefixIsInvalid() {
        byte[] code = new byte[23];
        code[0] = 0x00;
        code[1] = 0x01;
        code[2] = 0x00;

        assertFalse(DelegationCodeResolver.isDelegatedCode(code));
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenNonceExceedsLimit() {
        byte[] invalidNonce = new BigInteger("FFFFFFFFFFFFFFFF", 16).toByteArray();

       var tuple =
                new SetCodeAuthorization(
                        ZERO_CHAIN_ID,
                        randomAddress(),
                        invalidNonce,
                        placeholderSignature()
                );

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Nonce must be < 2^64 - 1", ex.getMessage());
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenSignatureRecoveryFails() {
        ECDSASignature signature = mock(ECDSASignature.class);

        when(signature.getV()).thenReturn(Transaction.LOWER_REAL_V);
        when(signature.getR()).thenReturn(R_WITHOUT_CURVE_POINT);
        when(signature.getS()).thenReturn(ONE);
        when(signature.validateComponentsWithoutV()).thenReturn(true);

        var tuple = new SetCodeAuthorization(
                        ZERO_CHAIN_ID,
                        randomAddress(),
                        new byte[]{0x01},
                        signature
                );
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Signature recovery failed", ex.getMessage());
    }

    @Test
    void processAuthorizationTuple_shouldAllowNonceOneLessThanLimit() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        byte[] maxValidNonce = new BigInteger("FFFFFFFFFFFFFFFE", 16).toByteArray();

        var tuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                maxValidNonce,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(new BigInteger(1, maxValidNonce));

        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
        verify(repository).increaseNonce(authority);
        assertEquals(9500L, refund);
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenAuthorityHasNonDelegatedCode() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        var tuple = createValidAuthorizationTuple(
                randomAddress(),
                NONCE_ONE,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(new byte[]{0x01, 0x02, 0x03});
        when(repository.getNonce(authority)).thenReturn(ONE);

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Authority contains non-delegated code", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenDelegatedCodeHasValidPrefixButInvalidLength() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        byte[] invalidDelegatedCode = new byte[22];
        invalidDelegatedCode[0] = (byte) 0xef;
        invalidDelegatedCode[1] = 0x01;
        invalidDelegatedCode[2] = 0x00;

        var tuple = createValidAuthorizationTuple(
                randomAddress(),
                NONCE_ONE,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(invalidDelegatedCode);
        when(repository.getNonce(authority)).thenReturn(ONE);

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Authority contains non-delegated code", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenAuthorityHasIndicatorCodeButIsNotAnActiveDelegation() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        var tuple = createValidAuthorizationTuple(
                randomAddress(),
                NONCE_ONE,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(createDelegatedCode(randomAddress()));
        when(repository.isActiveDelegatedEOA(authority)).thenReturn(false);
        when(repository.getNonce(authority)).thenReturn(ONE);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple));

        assertEquals("Authority contains non-delegated code", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }


    @Test
    void processAuthorizationTuple_shouldAcceptEmptyCodeWithoutClassifyingTheAuthority() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        var tuple = createValidAuthorizationTuple(delegated, NONCE_ONE, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(EMPTY_CODE);
        when(repository.hasDelegationAuthority(authority)).thenReturn(true);
        when(repository.getNonce(authority)).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        verify(repository, never()).isActiveDelegatedEOA(any());
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(authority);
    }

     @ParameterizedTest
     @CsvSource({
             "30, 31",
             "31, 30",
             "32, 34",
             "34, 32",
             "127, 128",
             "128, 127",
             "128, 255",
             "255, 128",
             "254, 255",
             "255, 254"
     })
     void processAuthorizationTuple_shouldRejectNonZeroChainId_whenOuterChainIdDoesNotMatch(long authorizationChainIdValue, long outerChainIdValue) {
         BigInteger authorizationChainId = BigInteger.valueOf(authorizationChainIdValue);
         BigInteger outerChainId = BigInteger.valueOf(outerChainIdValue);

         var tuple = new SetCodeAuthorization(authorizationChainId, randomAddress(), NONCE_ONE, placeholderSignature());

         IllegalStateException ex = assertThrows(
                 IllegalStateException.class,
                 () -> executor.processAuthorizationTuple(
                         repository,
                         outerChainId,
                         tuple
                 )
         );

         assertEquals("Chain ID mismatch", ex.getMessage());

         verify(repository, never()).getCode(any());
         verify(repository, never()).getNonce(any());
         verify(repository, never()).saveCode(any(), any());
         verify(repository, never()).increaseNonce(any());
     }

     @ParameterizedTest
     @ValueSource(longs = {
             MAINNET_CHAIN_ID,
             TESTNET_CHAIN_ID,
             32,
             REGTEST_CHAIN_ID,
             TESTNET2_CHAIN_ID,
             50,
             127,
             128,
             255
     })
     void processAuthorizationTuple_shouldAllowNonZeroChainId_whenOuterChainIdMatches(long chainIdValue) {
         ECKey authorityKey = new ECKey();
         RskAddress authority = new RskAddress(authorityKey.getAddress());

         BigInteger chainId = BigInteger.valueOf(chainIdValue);

         var tuple = createValidAuthorizationTuple(
                 RskAddress.ZERO_ADDRESS,
                 NONCE_ONE,
                 chainId,
                 authorityKey
         );

         when(repository.getCode(authority)).thenReturn(null);
         when(repository.getNonce(authority)).thenReturn(NONCE_ONE_VALUE);

         assertDoesNotThrow(() ->
                 executor.processAuthorizationTuple(repository, chainId, tuple)
         );

         verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
         verify(repository).increaseNonce(authority);
     }

    @Test
    void processAuthorizationTuple_shouldSaveExactDelegatedAddressInCode() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        var tuple = createValidAuthorizationTuple(
                delegated,
                NONCE_ONE,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        byte[] expectedCode = createDelegatedCode(delegated);

        verify(repository).saveCode(eq(authority), aryEq(expectedCode));
        verify(repository).increaseNonce(authority);
    }

    @Test
    void processAuthorizationTuple_shouldTreatLeadingZeroByteAsSameNonce() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        byte[] tupleNonce = new byte[]{0x00, 0x01};

        var tuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                tupleNonce,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);


        assertDoesNotThrow(() -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple));

        verify(repository).saveCode(eq(authority), any());
        verify(repository).increaseNonce(authority);
    }

    @Test
    void processAuthorizationTuple_shouldRejectMismatchedNonce() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        byte[] authorizationNonce = new byte[]{0x02};

        var tuple = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS,
                authorizationNonce,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Authority nonce mismatch", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldClearCode_whenDelegatedAddressIsNullAddress() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        var tuple = createValidAuthorizationTuple(
                RskAddress.nullAddress(),
                NONCE_ONE,
                ZERO_CHAIN_ID,
                authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
        verify(repository).increaseNonce(authority);
    }

    @Test
    void processAuthorizationTuple_shouldThrow_whenSignatureSIsTooHigh() {
        var tuple = authorizationWithRecoverableSignatureAndS(SECP256K1N_HALF.add(ONE));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Signature s exceeds secp256k1n / 2", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_highS_throws() {
        var tuple = authorizationWithRecoverableSignatureAndS(
                BigInteger.ONE.shiftLeft(256).subtract(ONE));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Signature r and s must be in [1, secp256k1n)", ex.getMessage());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldAcceptSignatureSJustBelowHalfCurveOrder() {
        var tuple = authorizationWithRecoverableSignatureAndS(SECP256K1N_HALF.subtract(ONE));

        when(repository.getCode(any())).thenReturn(null);
        when(repository.getNonce(any())).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        verify(repository).saveCode(any(), aryEq(EMPTY_CODE));
        verify(repository).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldAcceptSignatureSEqualToHalfCurveOrder() {
        var tuple = authorizationWithRecoverableSignatureAndS(SECP256K1N_HALF);

        when(repository.getCode(any())).thenReturn(null);
        when(repository.getNonce(any())).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        verify(repository).saveCode(any(), aryEq(EMPTY_CODE));
        verify(repository).increaseNonce(any());
    }

    @Test
    void processAuthorizationTuple_shouldNotReadRepository_whenChainIdIsInvalid() {
        var tuple = new SetCodeAuthorization(
                BigInteger.valueOf(9999),
                randomAddress(),
                NONCE_ONE,
                placeholderSignature()
        );

        assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        verify(repository, never()).getCode(any());
        verify(repository, never()).getNonce(any());
        verify(repository, never()).saveCode(any(), any());
        verify(repository, never()).increaseNonce(any());
    }

    @Test
    void verifyAuthorityNonce_shouldThrow_whenNonceDoesNotMatch() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        byte[] tupleNonce = new byte[]{0x01};
        byte[] repositoryNonce = new byte[]{0x02};

        var tuple = createValidAuthorizationTuple(randomAddress(), tupleNonce, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(new BigInteger(1, repositoryNonce));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
        );

        assertEquals("Authority nonce mismatch", ex.getMessage());
        verify(repository, never()).increaseNonce(any());
        verify(repository, never()).saveCode(any(), any());
    }


    @Test
    void calculateRefund_shouldReturnZeroForEip161EmptyAuthority() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, new byte[0], ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(new byte[]{});
        when(repository.getNonce(authority)).thenReturn(ZERO);
        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        assertEquals(0L, refund);
    }

    @Test
    void calculateRefund_shouldReturnExpectedRefundForEmptyCodeWithNonce() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        byte[] tupleNonce = new byte[]{0x01};
        var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, tupleNonce, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(new byte[]{});
        when(repository.getNonce(authority)).thenReturn(new BigInteger(1, tupleNonce));
        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        assertEquals(9500L, refund);
    }

    @Test
    void calculateRefund_shouldReturnExpectedRefundForEmptyCodeWithBalance() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, new byte[0], ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(new byte[]{});
        when(repository.getNonce(authority)).thenReturn(ZERO);
        when(repository.getBalance(authority)).thenReturn(Coin.valueOf(1));
        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        assertEquals(9500L, refund);
    }

    @Test
    void calculateRefund_shouldReturnExpectedRefundForDelegatedCode()  {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegatedAddress = randomAddress();
        var tuple = createValidAuthorizationTuple(randomAddress(), NONCE_ONE, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(createDelegatedCode(delegatedAddress));
        when(repository.isActiveDelegatedEOA(authority)).thenReturn(true);
        when(repository.getNonce(authority)).thenReturn(ONE);

        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        assertEquals(9500L, refund);
    }

    @Test
    void writeDelegation_shouldClearCode_whenDelegatedAddressIsZero()  {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());

        var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS,
                NONCE_ONE, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
        verify(repository).increaseNonce(authority);
    }

    @Test
    void writeDelegation_shouldSaveDelegatedCode() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        var tuple = createValidAuthorizationTuple(delegated, NONCE_ONE, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ONE);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(eq(authority));
    }

    @Test
    void verifyAuthorityNonceShouldAcceptSameNumericNonceWithDifferentByteRepresentations() {
        BigInteger expectedNonce = new BigInteger(1, new byte[] {(byte) 0x80});
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        var tuple = createValidAuthorizationTuple(delegated, new byte[] {0x00, (byte) 0x80}, ZERO_CHAIN_ID, authorityKey);

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(expectedNonce);

        executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(eq(authority));
    }

    @Test
    void processAuthorizationTuple_shouldAcceptFreshAuthorityWithEmptyNonceAsZero() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        var tuple = createValidAuthorizationTuple(
                 delegated,
                 new byte[0],
                 ZERO_CHAIN_ID,
                 authorityKey
         );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(ZERO);

        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        assertEquals(0L, refund);
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(authority);
     }

    @Test
    void processAuthorizationTuple_shouldAcceptNonce128WhenAuthorizationUsesMinimalUnsignedBytes() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        byte[] authorizationNonce = new byte[] {(byte) 0x80};

        var tuple = createValidAuthorizationTuple(
                 delegated,
                 authorizationNonce,
                 ZERO_CHAIN_ID,
                 authorityKey
         );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(BigInteger.valueOf(128));

        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        assertEquals(9500L, refund);
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(authority);
     }

    @Test
    void processAuthorizationTuple_shouldAcceptNonce255WhenAuthorizationUsesMinimalUnsignedBytes() {
        ECKey authorityKey = new ECKey();
        RskAddress authority = new RskAddress(authorityKey.getAddress());
        RskAddress delegated = randomAddress();

        byte[] authorizationNonce = new byte[] {(byte) 0xff};

        var tuple = createValidAuthorizationTuple(
                 delegated,
                 authorizationNonce,
                 ZERO_CHAIN_ID,
                 authorityKey
        );

        when(repository.getCode(authority)).thenReturn(null);
        when(repository.getNonce(authority)).thenReturn(BigInteger.valueOf(255));

        long refund = executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple);

        assertEquals(9500L, refund);
        verify(repository).saveCode(eq(authority), aryEq(createDelegatedCode(delegated)));
        verify(repository).increaseNonce(authority);
     }

     @ParameterizedTest
     @ValueSource(ints = {2, 3, 4, 7, 255})
     void processAuthorizationTuple_shouldThrow_whenYParityIsOutsideParityRange(int yParity) {
         var tuple = authorizationWithYParity(yParity);

         IllegalStateException ex = assertThrows(
                 IllegalStateException.class,
                 () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
         );

         assertEquals("Signature y_parity must be 0 or 1", ex.getMessage());
         verify(repository, never()).saveCode(any(), any());
         verify(repository, never()).increaseNonce(any());
     }

     @ParameterizedTest
     @MethodSource("signatureComponentsOutsideCurveRange")
     void processAuthorizationTuple_shouldThrow_whenSignatureComponentsAreOutsideCurveRange(
             BigInteger r, BigInteger s) {
         var tuple = authorizationWithSignatureComponents(r, s);

         IllegalStateException ex = assertThrows(
                 IllegalStateException.class,
                 () -> executor.processAuthorizationTuple(repository, ZERO_CHAIN_ID, tuple)
         );

         assertEquals("Signature r and s must be in [1, secp256k1n)", ex.getMessage());
         verify(repository, never()).saveCode(any(), any());
         verify(repository, never()).increaseNonce(any());
     }

     private static Stream<Arguments> signatureComponentsOutsideCurveRange() {
         BigInteger curveOrder = Constants.getSECP256K1N();
         return Stream.of(
                 Arguments.of(ZERO, ONE),
                 Arguments.of(curveOrder, ONE),
                 Arguments.of(ONE, ZERO),
                 Arguments.of(ONE, curveOrder)
         );
     }

     private static ECDSASignature placeholderSignature() {
         return ECDSASignature.fromComponents(new byte[]{0x01}, new byte[]{0x01}, Transaction.LOWER_REAL_V);
     }

     private SetCodeAuthorization authorizationWithSignatureComponents(BigInteger r, BigInteger s) {
         SetCodeAuthorization signed = createValidAuthorizationTuple(
                 RskAddress.ZERO_ADDRESS, NONCE_ONE, ZERO_CHAIN_ID, new ECKey());
         ECDSASignature signature = ECDSASignature.fromComponents(
                 BigIntegers.asUnsignedByteArray(r),
                 BigIntegers.asUnsignedByteArray(s),
                 signed.getSignature().getV()
         );

         return new SetCodeAuthorization(ZERO_CHAIN_ID, RskAddress.ZERO_ADDRESS, NONCE_ONE, signature);
     }

     private SetCodeAuthorization authorizationWithYParity(int yParity) {
         SetCodeAuthorization signed = createValidAuthorizationTuple(
                 RskAddress.ZERO_ADDRESS, NONCE_ONE, ZERO_CHAIN_ID, new ECKey());
         ECDSASignature signature = ECDSASignature.fromComponents(
                 BigIntegers.asUnsignedByteArray(signed.getSignature().getR()),
                 BigIntegers.asUnsignedByteArray(signed.getSignature().getS()),
                 (byte) (Transaction.LOWER_REAL_V + yParity)
         );

         return new SetCodeAuthorization(ZERO_CHAIN_ID, RskAddress.ZERO_ADDRESS, NONCE_ONE, signature);
     }

     @ParameterizedTest
     @ValueSource(longs = {
             MAINNET_CHAIN_ID,
             TESTNET_CHAIN_ID,
             32,
             REGTEST_CHAIN_ID,
             TESTNET2_CHAIN_ID,
             127,
             128,
             255
     })
     void processAuthorizationTuple_shouldAllowUniversalChainId_withAnyOuterChainId(long outerChainIdValue) {
         ECKey authorityKey = new ECKey();
         RskAddress authority = new RskAddress(authorityKey.getAddress());

         var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, NONCE_ONE, ZERO_CHAIN_ID, authorityKey);

         when(repository.getCode(authority)).thenReturn(null);
         when(repository.getNonce(authority)).thenReturn(NONCE_ONE_VALUE);

         assertDoesNotThrow(() ->
                 executor.processAuthorizationTuple(
                         repository,
                         BigInteger.valueOf(outerChainIdValue),
                         tuple
                 )
         );

         verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
         verify(repository).increaseNonce(authority);
     }

     @Test
     void processAuthorizationTuple_shouldNotRequireChainIdToBelongToKnownNetworkList() {
         ECKey authorityKey = new ECKey();
         RskAddress authority = new RskAddress(authorityKey.getAddress());

         BigInteger chainId = BigInteger.valueOf(50);

         var tuple = createValidAuthorizationTuple(RskAddress.ZERO_ADDRESS, NONCE_ONE, chainId, authorityKey);

         when(repository.getCode(authority)).thenReturn(null);
         when(repository.getNonce(authority)).thenReturn(NONCE_ONE_VALUE);

         assertDoesNotThrow(() ->
                 executor.processAuthorizationTuple(repository, chainId, tuple)
         );

         verify(repository).saveCode(eq(authority), aryEq(EMPTY_CODE));
         verify(repository).increaseNonce(authority);
     }


    private SetCodeAuthorization createValidAuthorizationTuple(
            RskAddress delegatedAddress,
            byte[] nonce,
            BigInteger chainId,
            ECKey authorityKey
    ) {

        byte[] nonceBytes = CommonParsingUtils.unsignedBytes(new BigInteger(1, nonce));
        byte[] rlpEncoded = RLP.encodeList(
                RLP.encodeBigInteger(chainId),
                RLP.encodeElement(delegatedAddress.getBytes()),
                RLP.encodeElement(nonceBytes)
        );

        byte[] payload = new byte[1 + rlpEncoded.length];
        payload[0] = 0x05;

        System.arraycopy(rlpEncoded, 0, payload, 1, rlpEncoded.length);

        ECDSASignature signature = ECDSASignature.fromSignature(authorityKey.sign(HashUtil.keccak256(payload)));

        return new SetCodeAuthorization(
                        chainId,
                        delegatedAddress,
                        nonceBytes,
                        signature
                );
    }

    /**
     * Builds a tuple whose r and v come from a real signature, so key recovery succeeds and the
     * outcome depends only on the given s value.
     */
    private SetCodeAuthorization authorizationWithRecoverableSignatureAndS(BigInteger s) {
        SetCodeAuthorization signed = createValidAuthorizationTuple(
                RskAddress.ZERO_ADDRESS, NONCE_ONE, ZERO_CHAIN_ID, new ECKey());
        ECDSASignature signature = ECDSASignature.fromComponents(
                BigIntegers.asUnsignedByteArray(signed.getSignature().getR()),
                BigIntegers.asUnsignedByteArray(s),
                signed.getSignature().getV()
        );

        return new SetCodeAuthorization(ZERO_CHAIN_ID, RskAddress.ZERO_ADDRESS, NONCE_ONE, signature);
    }

    private byte[] createDelegatedCode(RskAddress delegatedAddress) {
        byte[] delegatedAddressBytes = delegatedAddress.getBytes();
        byte[] codeToSet = new byte[23];
        byte[] delegationPrefix = new byte[] {(byte) 0xef, 0x01, 0x00};
        System.arraycopy(delegationPrefix, 0, codeToSet, 0, 3);
        System.arraycopy(delegatedAddressBytes, 0, codeToSet, 3, 20);
        return codeToSet;
    }

    private RskAddress randomAddress() {
        ECKey key = new ECKey();
        return new RskAddress(key.getAddress());
    }
}
