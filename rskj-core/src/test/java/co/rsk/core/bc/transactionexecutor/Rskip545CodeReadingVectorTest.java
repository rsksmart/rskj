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

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.Account;
import org.ethereum.core.Repository;
import org.ethereum.vm.DataWord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.core.bc.BlockExecutorTest.createAccount;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.executeLegacyCall;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.rskip545Active;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.saveCode;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.saveDelegation;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Known-answer tests for the "Code reading on a delegated account" vectors of the RSKIP-545 spec.
 * A contract reads the code of the delegated account {@code A} and of its delegate {@code D}, calls
 * {@code A}, and stores each result in its own slot. Every expected value is a spec literal.
 */
class Rskip545CodeReadingVectorTest {

    private static final RskAddress DELEGATE = new RskAddress("1234567890123456789012345678901234567890");
    /** CODESIZE PUSH1 0x00 MSTORE PUSH1 0x20 PUSH1 0x00 RETURN: returns the size of the executing code. */
    private static final byte[] DELEGATE_CODE = Hex.decode("3860005260206000f3");
    private static final byte[] INDICATOR_TO_DELEGATE = Hex.decode("ef01001234567890123456789012345678901234567890");
    private static final byte[] DELEGATION_INDICATOR_HASH = Hex.decode("50ee8ea5591e28c2efaa0b2d630b17069144a5c286ff271c822335086104b976");

    private static final DataWord EXTCODESIZE_OF_A = DataWord.valueOf(0);
    private static final DataWord EXTCODEHASH_OF_A = DataWord.valueOf(1);
    private static final DataWord EXTCODECOPY_OF_A = DataWord.valueOf(2);
    private static final DataWord EXTCODESIZE_OF_D = DataWord.valueOf(3);
    private static final DataWord RETURN_OF_CALL_TO_A = DataWord.valueOf(4);
    private static final DataWord SUCCESS_OF_CALL_TO_A = DataWord.valueOf(5);

    private Repository track;
    private RskAddress reader;

    @BeforeEach
    void readCodeOfDelegatedAccount() {
        TestSystemProperties config = rskip545Active();
        track = createRepository().startTracking();

        Account sender = createAccount("rskip545CodeReadingSender", track, Coin.valueOf(6_000_000));
        Account readerAccount = createAccount("rskip545CodeReadingReader", track, Coin.ZERO);
        Account authority = createAccount("rskip545CodeReadingAuthority", track, Coin.ZERO);
        reader = readerAccount.getAddress();

        track.createAccount(DELEGATE);
        track.initializeStorage(DELEGATE);
        track.saveCode(DELEGATE, DELEGATE_CODE);
        saveDelegation(track, authority, INDICATOR_TO_DELEGATE);
        saveCode(track, readerAccount, readerCode(authority.getAddress()));
        track.commit();

        executeLegacyCall(config, track, sender, readerAccount);
    }

    @Test
    void extcodesizeOfTheDelegatedAccount_is23() {
        assertEquals(DataWord.valueOf(23), slot(EXTCODESIZE_OF_A));
    }

    @Test
    void extcodecopyOfTheDelegatedAccount_copiesTheIndicator() {
        byte[] word = new byte[32];
        System.arraycopy(INDICATOR_TO_DELEGATE, 0, word, 0, INDICATOR_TO_DELEGATE.length);
        assertEquals(DataWord.valueOf(word), slot(EXTCODECOPY_OF_A));
    }

    @Test
    void extcodehashOfTheDelegatedAccount_isTheSpecHash() {
        assertEquals(DataWord.valueOf(DELEGATION_INDICATOR_HASH), slot(EXTCODEHASH_OF_A));
    }

    @Test
    void extcodesizeOfTheDelegate_is9() {
        assertEquals(DataWord.valueOf(9), slot(EXTCODESIZE_OF_D));
    }

    @Test
    void callToTheDelegatedAccount_returnsTheCodesizeOfTheDelegate() {
        assertEquals(DataWord.ONE, slot(SUCCESS_OF_CALL_TO_A), "call to A succeeds");
        assertEquals(DataWord.valueOf(9), slot(RETURN_OF_CALL_TO_A), "CODESIZE inside the call to A");
    }

    private DataWord slot(DataWord key) {
        DataWord value = track.getStorageValue(reader, key);
        return value == null ? DataWord.ZERO : value;
    }

    /**
     * <pre>{@code
     * sstore(0, extcodesize(A))
     * sstore(1, extcodehash(A))
     * extcodecopy(A, 0, 0, 23)  sstore(2, mload(0))
     * sstore(3, extcodesize(D))
     * sstore(5, call(gas(), A, 0, 0, 0, 0x20, 0x20))  sstore(4, mload(0x20))
     * }</pre>
     */
    private static byte[] readerCode(RskAddress authority) {
        String pushA = "73" + authority.toHexString();
        String pushD = "73" + DELEGATE.toHexString();
        String code = pushA + "3b" + "600055"
                + pushA + "3f" + "600155"
                + "6017" + "6000" + "6000" + pushA + "3c" + "600051" + "600255"
                + pushD + "3b" + "600355"
                + "6020" + "6020" + "6000" + "6000" + "6000" + pushA + "5a" + "f1" + "600555"
                + "602051" + "600455"
                + "00";
        return Hex.decode(code);
    }
}
