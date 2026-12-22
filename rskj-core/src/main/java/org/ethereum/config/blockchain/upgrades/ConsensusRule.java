/*
 * This file is part of RskJ
 * Copyright (C) 2019 RSK Labs Ltd.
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

package org.ethereum.config.blockchain.upgrades;

public enum ConsensusRule {
    ARE_BRIDGE_TXS_PAID("areBridgeTxsPaid"),
    RSKIP85("rskip85"),
    RSKIP87("rskip87"),
    RSKIP88("rskip88"),
    RSKIP89("rskip89"),
    RSKIP90("rskip90"),
    RSKIP91("rskip91"),
    RSKIP92("rskip92"),
    RSKIP97("rskip97"),
    RSKIP98("rskip98"),
    RSKIP103("rskip103"),
    RSKIP106("rskip106"),
    RSKIP110("rskip110"),
    RSKIP119("rskip119"),
    RSKIP120("rskip120"),
    RSKIP122("rskip122"),
    RSKIP123("rskip123"),
    RSKIP124("rskip124"),
    RSKIP125("rskip125"),
    RSKIP126("rskip126"),
    RSKIP132("rskip132"),
    RSKIP134("rskip134"),
    RSKIP136("rskip136"),
    RSKIP137("rskip137"),
    RSKIP140("rskip140"),
    RSKIP143("rskip143"),
    RSKIP144("rskip144"), // Parallel tx execution
    RSKIP146("rskip146"),
    RSKIP150("rskip150"),
    RSKIP151("rskip151"),
    RSKIP152("rskip152"),
    RSKIP153("rskip153"), // BLAKE2 Compression Function Precompiled
    RSKIP156("rskip156"),
    RSKIP169("rskip169"),
    RSKIP170("rskip170"),
    RSKIP171("rskip171"),
    RSKIP174("rskip174"),
    RSKIP176("rskip176"),
    RSKIP179("rskip179"), // BTC-RSK timestamp linking
    RSKIP180("rskip180"), // Limit RSK merged mining merkle proof
    RSKIP181("rskip181"), // Peg-in rejection events
    RSKIP186("rskip186"), // Active Federation creation block height registration
    RSKIPUMM("rskipUMM"),
    RSKIP185("rskip185"), // Peg-out refund and events
    RSKIP191("rskip191"),
    RSKIP197("rskip197"), // Handle error in Precompile Contracts execution.
    RSKIP199("rskip199"),
    RSKIP200("rskip200"),
    RSKIP201("rskip201"),
    RSKIP203("rskip203"), // From RSKIP-203 get call stack depth
    RSKIP218("rskip218"), // New rewards fee adddress
    RSKIP219("rskip219"),
    RSKIP220("rskip220"),
    RSKIP252("rskip252"), // Transaction Gas Price Cap
    RSKIP271("rskip271"), // Peg Out Batching
    RSKIP284("rskip284"),
    RSKIP290("rskip290"), // Testnet difficulty should drop to a higher difficulty
    RSKIP293("rskip293"), // Flyover improvements
    RSKIP294("rskip294"),
    RSKIP297("rskip297"), // Increase max timestamp difference between btc and rsk blocks for Testnet
    RSKIP305("rskip305"), // bridge segwit-compatible
    RSKIP326("rskip326"), // release_request_received event update to use base58 for btcDestinationAddress
    RSKIP351("rskip351"), // block header extension v1
    RSKIP353("rskip353"),
    RSKIP357("rskip357"),
    RSKIP374("rskip374"),
    RSKIP375("rskip375"),
    RSKIP376("rskip376"),
    RSKIP377("rskip377"),
    RSKIP378("rskip378"), // Enforce release transaction size limit
    RSKIP379("rskip379"),
    RSKIP383("rskip383"),
    RSKIP385("rskip385"),
    RSKIP398("rskip398"),
    RSKIP400("rskip400"), // From EIP-2028 calldata gas cost reduction
    RSKIP412("rskip412"), // From EIP-3198 BASEFEE opcode
    RSKIP415("rskip415"),
    RSKIP417("rskip417"),
    RSKIP419("rskip419"),
    RSKIP427("rskip427"),
    RSKIP428("rskip428"),
    RSKIP434("rskip434"),
    RSKIP438("rskip438"),
    RSKIP445("rskip445"), // From EIP-5656 MCOPY instruction
    RSKIP446("rskip446"), // Transient storage opcodes addition implementing EIP-1153
    RSKIP453("rskip453"),
    RSKIP454("rskip454"),
    RSKIP455("rskip455"), // Migration transaction with multiple UTXOs (MTMU)
    RSKIP459("rskip459"),
    RSKIP460("rskip460"),
    RSKIP502("rskip502"), // PowPeg and Union Bridge integration
    RSKIP516("rskip516"), // Addition of precompiled contracts for add and mul operations on the secp256k1 curve
    RSKIP529("rskip529"), // New storage cells in Bridge native contract for base and super events info
    RSKIP535("rskip535"), // BaseEvent for the union bridge
    RSKIP536("rskip536"), // Additional methods for BlockHeader precompiled contract
    RSKIP540("rskip540"), // Min pegout value as the extra pegout in getEstimatedFeesForNextPegOutEvent, and enables getEstimatedFeesForPegOutAmount
    RSKIP543("rskip543"), // Typed transactions
    RSKIP544("rskip544"), // From EIP-3541 Reject new contract code starting with the 0xEF byte
    RSKIP545("rskip545"), // RSKIP-545: Account Abstraction / EOA set-code delegation (EIP-7702-compatible)
    RSKIP546("rskip546"), // Type 1 and Type 2 transaction formats (EIP-2930/EIP-1559 encoding)
    RSKIP551("rskip551"), // Disable RSKIP459
    RSKIP552("rskip552"), // Blake2F improvements in data handling
    RSKIP559("rskip559"), // Pegouts deterministic sorting
    RSKIP643("rskip643"), // Adds registerPegoutTransaction method to the Bridge
    RSKIP692("rskip692"), // Precompiled contract exception handling on direct-call path
    ;

    private final String configKey;

    ConsensusRule(String configKey) {
        this.configKey = configKey;
    }

    public String getConfigKey() {
        return configKey;
    }

    public static ConsensusRule fromConfigKey(String configKey) {
        for (ConsensusRule consensusRule : ConsensusRule.values()) {
            if (consensusRule.configKey.equals(configKey)) {
                return consensusRule;
            }
        }

        throw new IllegalArgumentException(String.format("Unknown consensus rule %s", configKey));
    }
}
