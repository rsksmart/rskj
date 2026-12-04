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

package org.ethereum.core.genesis;

import co.rsk.core.RskAddress;
import co.rsk.db.StateRootHandler;
import co.rsk.db.StateRootsStoreImpl;
import co.rsk.trie.TrieStoreImpl;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.Genesis;
import org.ethereum.datasource.HashMapDB;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


class GenesisCodeHashTest {

    private static final RskAddress CONTRACT = new RskAddress("1000000000000000000000000000000000000001");
    private static final String CODE = "60606040";

    @Test
    void alloc_withCodeHash_loadsTheCode() {
        final String CODE_HASH = "8a40f6cce2f77a995f523fbd2c8c0a861b1888e16cbe7d49f3ef1406d4c15e7c";
        Genesis genesis = loadContract("""
                "code": "%s", "codeHash": "%s"
                """.formatted(CODE, CODE_HASH));

        assertArrayEquals(Hex.decode(CODE), genesis.getCodes().get(CONTRACT));
    }

    @Test
    void alloc_withoutCodeHash_loadsTheCode() {
        Genesis genesis = loadContract("""
                "code": "%s"
                """.formatted(CODE));

        assertArrayEquals(Hex.decode(CODE), genesis.getCodes().get(CONTRACT));
    }

    @Test
    void alloc_emptyCode_loadsAnEmptyCode() {
        final String EMPTY_CODE_HASH = "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470";
        Genesis genesis = loadContract("""
                "code": "", "codeHash": "%s"
                """.formatted(EMPTY_CODE_HASH));

        assertArrayEquals(new byte[0], genesis.getCodes().get(CONTRACT));
    }

    @Test
    void alloc_codeHashPrefixedWith0x_loadsTheCode() {
        final String CODE_HASH = "0x8a40f6cce2f77a995f523fbd2c8c0a861b1888e16cbe7d49f3ef1406d4c15e7c";
        Genesis genesis = loadContract("""
                "code": "%s", "codeHash": "%s"
                """.formatted(CODE, CODE_HASH));

        assertArrayEquals(Hex.decode(CODE), genesis.getCodes().get(CONTRACT));
    }

    @Test
    void alloc_codeHashNotMatchingTheCode_isRejected() {
        final String OTHER_CODE_HASH = "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470";
        GenesisLoaderException exception = assertThrows(GenesisLoaderException.class, () -> loadContract("""
                "code": "%s", "codeHash": "%s"
                """.formatted(CODE, OTHER_CODE_HASH)));

        assertTrue(exception.getMessage().contains(OTHER_CODE_HASH));
        assertTrue(exception.getMessage().contains("8a40f6cce2f77a995f523fbd2c8c0a861b1888e16cbe7d49f3ef1406d4c15e7c"));
    }

    @Test
    void alloc_emptyCodeWithANonEmptyCodeHash_isRejected() {
        final String CODE_HASH = "8a40f6cce2f77a995f523fbd2c8c0a861b1888e16cbe7d49f3ef1406d4c15e7c";
        assertThrows(GenesisLoaderException.class, () -> loadContract("""
                "code": "", "codeHash": "%s"
                """.formatted(CODE_HASH)));
    }

    @Test
    void alloc_unknownFieldInTheContract_isStillRejected() {
        assertThrows(GenesisLoaderException.class, () -> loadContract("""
                "cod": "%s"
                """.formatted(CODE)));
    }

    private static Genesis loadContract(String contractFields) {
        String genesisJson = """
                {
                  "alloc": {
                    "%s": {
                      "balance": "1000",
                      "contract": { %s, "data": {} }
                    }
                  },
                  "nonce": "0x0000000000000000",
                  "difficulty": "0x10",
                  "mixhash": "0x0000000000000000000000000000000000000000000000000000000000000000",
                  "coinbase": "0x0000000000000000000000000000000000000000",
                  "timestamp": "0x00",
                  "parentHash": "0x0000000000000000000000000000000000000000000000000000000000000000",
                  "extraData": "0x00",
                  "gasLimit": "0x1000000000"
                }
                """.formatted(CONTRACT, contractFields);

        ActivationConfig activationConfig = ActivationConfigsForTest.regtest();

        return new GenesisLoaderImpl(
                activationConfig,
                new StateRootHandler(activationConfig, new StateRootsStoreImpl(new HashMapDB())),
                new TrieStoreImpl(new HashMapDB()),
                new ByteArrayInputStream(genesisJson.getBytes(StandardCharsets.UTF_8)),
                BigInteger.ZERO,
                false,
                false,
                true
        ).load();
    }
}
