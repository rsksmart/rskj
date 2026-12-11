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

import co.rsk.core.Coin;
import co.rsk.core.NetworkStateExporter;
import co.rsk.core.RskAddress;
import co.rsk.db.MutableTrieImpl;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.StateRootHandler;
import co.rsk.db.StateRootsStoreImpl;
import co.rsk.trie.Trie;
import co.rsk.trie.TrieStore;
import co.rsk.trie.TrieStoreImpl;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.Block;
import org.ethereum.core.BlockHeader;
import org.ethereum.core.Blockchain;
import org.ethereum.core.Genesis;
import org.ethereum.core.Repository;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.db.MutableRepository;
import org.ethereum.vm.DataWord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GenesisDelegationAuthorityTest {

    private static final RskAddress PLAIN_EOA = new RskAddress("1000000000000000000000000000000000000001");
    private static final RskAddress DELEGATED_EOA = new RskAddress("1000000000000000000000000000000000000002");
    private static final RskAddress CLEARED_DELEGATED_EOA = new RskAddress("1000000000000000000000000000000000000003");
    private static final RskAddress LOOKALIKE_CONTRACT = new RskAddress("1000000000000000000000000000000000000004");
    /** Only used by the round trip: a delegation that was authorized but never ran, so it holds no slots. */
    private static final RskAddress UNUSED_DELEGATED_EOA = new RskAddress("1000000000000000000000000000000000000005");

    private static final String DELEGATE_TARGET = "0000000000000000000000000000000000000002";
    /** The RSKIP-545 delegation indicator: the 0xef0100 prefix plus the 20-byte address it points at. */
    private static final String INDICATOR_CODE = "ef0100" + DELEGATE_TARGET;

    private static final String BALANCE = "1000000000000000000";
    private static final String DELEGATED_NONCE = "7";

    private static final String GENESIS_TEMPLATE = """
            {
              "alloc": %s,
              "nonce": "0x0000000000000000",
              "difficulty": "0x10",
              "mixhash": "0x0000000000000000000000000000000000000000000000000000000000000000",
              "coinbase": "0x0000000000000000000000000000000000000000",
              "timestamp": "0x00",
              "parentHash": "0x0000000000000000000000000000000000000000000000000000000000000000",
              "extraData": "0x00",
              "gasLimit": "0x1000000000"
            }
            """;

    private static final String ALLOC_TEMPLATE = """
            {
              "%s": {
                "balance": "%s"
              },
              "%s": {
                "balance": "%s",
                "nonce": "%s",
                "delegatedAuthority": true,
                "contract": { "code": "%s", "data": {} }
              },
              "%s": {
                "balance": "%s",
                "delegatedAuthority": true,
                "contract": { "code": "", "data": {} }
              },
              "%s": {
                "balance": "%s",
                "contract": { "code": "%s", "data": {} }
              }
            }
            """;

    private static final String TAXONOMY_ALLOC = ALLOC_TEMPLATE.formatted(
            PLAIN_EOA, BALANCE,
            DELEGATED_EOA, BALANCE, DELEGATED_NONCE, INDICATOR_CODE,
            CLEARED_DELEGATED_EOA, BALANCE,
            LOOKALIKE_CONTRACT, BALANCE, INDICATOR_CODE);

    private Genesis genesis;
    private Repository repository;

    @BeforeEach
    void loadTheTaxonomyAlloc() {
        genesis = loadGenesis(GENESIS_TEMPLATE.formatted(TAXONOMY_ALLOC));
        repository = intoRepository(genesis);
    }

    @Test
    void alloc_delegatedAuthorityField_isParsedIntoTheAccountState() {
        assertAll(
                () -> assertTrue(genesis.getAccounts().get(DELEGATED_EOA).hasDelegationAuthority()),
                () -> assertTrue(genesis.getAccounts().get(CLEARED_DELEGATED_EOA).hasDelegationAuthority()),
                () -> assertFalse(genesis.getAccounts().get(PLAIN_EOA).hasDelegationAuthority()),
                () -> assertFalse(genesis.getAccounts().get(LOOKALIKE_CONTRACT).hasDelegationAuthority(),
                        "an account without the field must not get the flag")
        );
    }

    @Test
    void loadGenesisInitalState_delegatedAccount_isRestoredAsDelegated() {
        assertAll(
                () -> assertTrue(repository.hasDelegationAuthority(DELEGATED_EOA)),
                () -> assertTrue(repository.isActiveDelegatedEOA(DELEGATED_EOA),
                        "consensus must resolve a restored delegated account as delegated"),
                () -> assertArrayEquals(Hex.decode(INDICATOR_CODE), repository.getCode(DELEGATED_EOA),
                        "the indicator must point at the same address it was exported with"),
                () -> assertEquals(new Coin(new BigInteger(BALANCE)), repository.getBalance(DELEGATED_EOA),
                        "restoring the flag must not disturb the rest of the account state"),
                () -> assertEquals(new BigInteger(DELEGATED_NONCE), repository.getNonce(DELEGATED_EOA))
        );
    }

    @Test
    void loadGenesisInitalState_clearedDelegatedAccount_keepsTheFlagWithoutTheIndicator() {
        assertAll(
                () -> assertTrue(repository.hasDelegationAuthority(CLEARED_DELEGATED_EOA)),
                () -> assertTrue(repository.isClearedDelegatedEOA(CLEARED_DELEGATED_EOA)),
                () -> assertFalse(repository.isActiveDelegatedEOA(CLEARED_DELEGATED_EOA),
                        "the flag alone, without the indicator, is not an active delegation"),
                () -> assertTrue(repository.hasInitializedStorage(CLEARED_DELEGATED_EOA),
                        "clearing a delegation does not remove the storage node the delegation created")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "60006000f3",                       // an ordinary contract
            "ef0100",                           // the indicator prefix without its address
            "ef0100" + DELEGATE_TARGET + "00",  // one byte too long
            "ef0101" + DELEGATE_TARGET          // the wrong indicator prefix
    })
    void alloc_delegatedAuthorityWithNonIndicatorCode_isRejected(String code) {
        GenesisLoaderException thrown = assertThrows(GenesisLoaderException.class, () -> loadGenesis(GENESIS_TEMPLATE.formatted(flaggedAccountAlloc(code))));
        assertTrue(thrown.getMessage().contains("neither empty nor a delegation indicator"), thrown.getMessage());
    }

    @Test
    void alloc_delegatedAuthorityWithIndicatorCode_isAccepted() {
        Repository restored = intoRepository(loadGenesis(GENESIS_TEMPLATE.formatted(flaggedAccountAlloc(INDICATOR_CODE))));
        assertTrue(restored.isActiveDelegatedEOA(CLEARED_DELEGATED_EOA));
    }

    @Test
    void loadGenesisInitalState_delegatedAuthorityWithoutContractNode_isRestoredAsAClearedDelegation() {
        Repository restored = intoRepository(loadGenesis(GENESIS_TEMPLATE.formatted(flaggedAccountAlloc(null))));

        assertAll(
                () -> assertTrue(restored.hasDelegationAuthority(CLEARED_DELEGATED_EOA)),
                () -> assertTrue(restored.hasInitializedStorage(CLEARED_DELEGATED_EOA), "an alloc carrying only the flag must get the storage node a cleared delegation has"),
                () -> assertTrue(restored.isClearedDelegatedEOA(CLEARED_DELEGATED_EOA)),
                () -> assertFalse(restored.isPlainEOA(CLEARED_DELEGATED_EOA)),
                () -> assertEquals(0, restored.getCodeLength(CLEARED_DELEGATED_EOA), "the account carries no code, exactly like a delegation cleared on chain")
        );
    }


    @Test
    void alloc_flagOnlyAccount_loadsTheSameStateRootAsTheEquivalentEmptyCodeContract() {
        byte[] flagOnly = loadGenesis(GENESIS_TEMPLATE.formatted(flaggedAccountAlloc(null))).getStateRoot();
        byte[] emptyCodeContract = loadGenesis(GENESIS_TEMPLATE.formatted(flaggedAccountAlloc(""))).getStateRoot();
        byte[] withoutTheFlag = loadGenesis(GENESIS_TEMPLATE.formatted(plainAccountAlloc())).getStateRoot();

        assertAll(
                () -> assertArrayEquals(emptyCodeContract, flagOnly, "a flag-only alloc and an empty-code contract node must produce the same state"),
                () -> assertFalse(Arrays.equals(withoutTheFlag, flagOnly), "and both must differ from the same account without the flag, or the comparison proves nothing")
        );
    }

    @Test
    void loadGenesisInitalState_indicatorShapedCodeWithoutTheField_isNotDelegated() {
        assertAll(
                () -> assertFalse(repository.hasDelegationAuthority(LOOKALIKE_CONTRACT)),
                () -> assertFalse(repository.isActiveDelegatedEOA(LOOKALIKE_CONTRACT),
                        "indicator-shaped code alone must not make an account delegated"),
                () -> assertTrue(repository.isRegularContract(LOOKALIKE_CONTRACT))
        );
    }

    @Test
    void loadGenesisInitalState_plainAccount_staysAPlainEOA() {
        assertAll(
                () -> assertTrue(repository.isPlainEOA(PLAIN_EOA)),
                () -> assertFalse(repository.hasDelegationAuthority(PLAIN_EOA))
        );
    }

    @Test
    void stateExportOfADelegatedAccount_canBeLoadedAsGenesis(@TempDir Path tempDir) throws IOException {
        TrieStore sourceStore = new TrieStoreImpl(new HashMapDB());
        MutableTrieImpl sourceTrie = new MutableTrieImpl(sourceStore, new Trie(sourceStore));
        MutableRepository source = new MutableRepository(sourceTrie);

        byte[] indicator = Hex.decode(INDICATOR_CODE);
        source.createAccount(DELEGATED_EOA);
        source.addBalance(DELEGATED_EOA, Coin.valueOf(42L));
        source.increaseNonce(DELEGATED_EOA);
        source.initializeStorage(DELEGATED_EOA);
        source.saveCode(DELEGATED_EOA, indicator);
        source.setDelegationAuthority(DELEGATED_EOA);
        source.addStorageBytes(DELEGATED_EOA, DataWord.ZERO, new byte[] { 0x2a });

        source.createAccount(UNUSED_DELEGATED_EOA);
        source.initializeStorage(UNUSED_DELEGATED_EOA);
        source.saveCode(UNUSED_DELEGATED_EOA, indicator);
        source.setDelegationAuthority(UNUSED_DELEGATED_EOA);

        // a delegation that was cleared: the flag stays behind, the indicator does not, and the
        // exporter writes the account with an empty "code"
        source.createAccount(CLEARED_DELEGATED_EOA);
        source.initializeStorage(CLEARED_DELEGATED_EOA);
        source.saveCode(CLEARED_DELEGATED_EOA, indicator);
        source.setDelegationAuthority(CLEARED_DELEGATED_EOA);
        source.saveCode(CLEARED_DELEGATED_EOA, new byte[0]);

        assertAll(
                () -> assertTrue(source.isActiveDelegatedEOA(DELEGATED_EOA), "the account to export must be delegated"),
                () -> assertTrue(source.isActiveDelegatedEOA(UNUSED_DELEGATED_EOA), "the account to export must be delegated"),
                () -> assertTrue(source.isClearedDelegatedEOA(CLEARED_DELEGATED_EOA), "the account to export must be cleared")
        );

        String dumpFile = tempDir.resolve("rskdump.json").toString();
        assertTrue(newExporter(sourceTrie).exportStatus(dumpFile, "", true, true), "dumpState must succeed");
        String exportedAlloc = new String(Files.readAllBytes(Path.of(dumpFile)), StandardCharsets.UTF_8);

        Repository restored = intoRepository(loadGenesis(GENESIS_TEMPLATE.formatted(exportedAlloc)));

        assertAll(
                () -> assertTrue(restored.hasDelegationAuthority(DELEGATED_EOA),
                        "the export carries the flag, so the reloaded account must keep it"),
                () -> assertTrue(restored.isActiveDelegatedEOA(DELEGATED_EOA),
                        "the delegation must survive a dumpState/genesis round trip"),
                () -> assertArrayEquals(indicator, restored.getCode(DELEGATED_EOA)),
                () -> assertEquals(Coin.valueOf(42L), restored.getBalance(DELEGATED_EOA)),
                () -> assertEquals(BigInteger.ONE, restored.getNonce(DELEGATED_EOA)),
                () -> assertArrayEquals(new byte[] { 0x2a }, restored.getStorageBytes(DELEGATED_EOA, DataWord.ZERO)),
                () -> assertTrue(restored.isActiveDelegatedEOA(UNUSED_DELEGATED_EOA),
                        "a delegation that never wrote storage must survive the round trip too"),
                () -> assertArrayEquals(indicator, restored.getCode(UNUSED_DELEGATED_EOA)),
                () -> assertTrue(restored.isClearedDelegatedEOA(CLEARED_DELEGATED_EOA),
                        "a cleared delegation must come back cleared, not as a plain EOA")
        );
    }

    private static String plainAccountAlloc() {
        return """
                {
                  "%s": {
                    "balance": "%s"
                  }
                }
                """.formatted(CLEARED_DELEGATED_EOA, BALANCE);
    }

    private static String flaggedAccountAlloc(String code) {
        String contractNode = code == null ? "" : ",\n                \"contract\": { \"code\": \"%s\", \"data\": {} }".formatted(code);

        return """
                {
                  "%s": {
                    "balance": "%s",
                    "delegatedAuthority": true%s
                  }
                }
                """.formatted(CLEARED_DELEGATED_EOA, BALANCE, contractNode);
    }

    private static NetworkStateExporter newExporter(MutableTrieImpl sourceTrie) {
        Blockchain blockchain = mock(Blockchain.class);
        Block block = mock(Block.class);
        BlockHeader header = mock(BlockHeader.class);
        when(blockchain.getBestBlock()).thenReturn(block);
        when(block.getHeader()).thenReturn(header);

        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        when(repositoryLocator.snapshotAt(header)).thenReturn(new MutableRepository(sourceTrie));

        return new NetworkStateExporter(repositoryLocator, blockchain);
    }

    private static Genesis loadGenesis(String genesisJson) {
        ActivationConfig activationConfig = ActivationConfigsForTest.regtest();
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());

        return new GenesisLoaderImpl(
                activationConfig,
                new StateRootHandler(activationConfig, new StateRootsStoreImpl(new HashMapDB())),
                trieStore,
                new ByteArrayInputStream(genesisJson.getBytes(StandardCharsets.UTF_8)),
                BigInteger.ZERO,
                false,
                false,
                true
        ).load();
    }

    private static Repository intoRepository(Genesis genesis) {
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = new MutableRepository(trieStore, new Trie(trieStore));
        GenesisLoaderImpl.loadGenesisInitalState(repository, genesis);
        return repository;
    }
}
