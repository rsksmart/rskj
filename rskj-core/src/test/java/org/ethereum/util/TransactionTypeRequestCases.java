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
package org.ethereum.util;

import co.rsk.core.Coin;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.rpc.CallArguments;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * JSON-RPC request shapes whose fields imply a transaction type, shared by the send, call and estimate tests.
 */
public final class TransactionTypeRequestCases {

    public static final String CHAIN_ID = "0x21";
    public static final String GAS_PRICE = "0x1";
    public static final String MAX_FEE = "0x2";
    public static final String MAX_PRIORITY = "0x1";

    private static final String GAS_PRICE_WITH_FEE_CAPS =
            "both gasPrice and (maxFeePerGas or maxPriorityFeePerGas) specified";

    public enum Field {
        GAS_PRICE, FEE_CAPS, MAX_PRIORITY_FEE_ONLY, ACCESS_LIST, EMPTY_ACCESS_LIST, AUTHORIZATION_LIST,
        EMPTY_AUTHORIZATION_LIST
    }

    /**
     * A request shape. {@code expectedType} is the type the send must produce, null when the send must refuse it
     * with -32602 and {@code sendError}.
     */
    public record Shape(String name, String type, String chainId, Set<Field> fields, TransactionType expectedType,
                        String sendError) {

        /** Clears the fee, list and type fields of {@code args}, then sets the ones of this shape. */
        public CallArguments applyTo(CallArguments args,
                                     CallArguments.AccessListEntry accessListEntry,
                                     CallArguments.AuthorizationListEntry authorization) {
            args.setGasPrice(null);
            args.setMaxFeePerGas(null);
            args.setMaxPriorityFeePerGas(null);
            args.setAccessList(null);
            args.setAuthorizationList(null);
            args.setType(type);
            args.setChainId(chainId);
            if (fields.contains(Field.GAS_PRICE)) {
                args.setGasPrice(GAS_PRICE);
            }
            if (fields.contains(Field.FEE_CAPS)) {
                args.setMaxFeePerGas(MAX_FEE);
                args.setMaxPriorityFeePerGas(MAX_PRIORITY);
            }
            if (fields.contains(Field.MAX_PRIORITY_FEE_ONLY)) {
                args.setMaxPriorityFeePerGas(MAX_PRIORITY);
            }
            if (fields.contains(Field.ACCESS_LIST)) {
                args.setAccessList(List.of(accessListEntry));
            }
            if (fields.contains(Field.EMPTY_ACCESS_LIST)) {
                args.setAccessList(List.of());
            }
            if (fields.contains(Field.AUTHORIZATION_LIST)) {
                args.setAuthorizationList(List.of(authorization));
            }
            if (fields.contains(Field.EMPTY_AUTHORIZATION_LIST)) {
                args.setAuthorizationList(List.of());
            }
            return args;
        }

        /**
         * Asserts that {@code tx} has the expected type, the chain id of the regtest node, and every fee and list field
         * of this shape.
         */
        public void assertCarriedBy(Transaction tx, CallArguments.AccessListEntry accessListEntry) {
            assertEquals(expectedType, tx.getType(), "type");
            assertEquals((byte) 33, tx.getChainId(), "chainId");
            if (fields.contains(Field.GAS_PRICE)) {
                assertEquals(Coin.valueOf(1), tx.getGasPrice(), "gasPrice");
            }
            if (fields.contains(Field.FEE_CAPS)) {
                assertEquals(Coin.valueOf(2), tx.getMaxFeePerGas(), "maxFeePerGas");
                assertEquals(Coin.valueOf(1), tx.getMaxPriorityFeePerGas(), "maxPriorityFeePerGas");
            }
            if (fields.contains(Field.ACCESS_LIST)) {
                assertArrayEquals(AccessListCodec.encodeAccessList(List.of(accessListEntry)), tx.getAccessListBytes(),
                        "accessList");
            }
            if (fields.contains(Field.EMPTY_ACCESS_LIST)) {
                assertArrayEquals(RLP.encodeList(), tx.getAccessListBytes(), "empty accessList");
            }
            if (fields.contains(Field.AUTHORIZATION_LIST)) {
                assertEquals(1, tx.getAuthorizationList() == null ? 0 : tx.getAuthorizationList().size(),
                        "authorizationList size");
            }
        }

        public Shape withType(String newType) {
            return new Shape(name, newType, chainId, fields, expectedType, sendError);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private TransactionTypeRequestCases() {
    }

    /** The access-list entry the shapes carry when they set {@link Field#ACCESS_LIST}. */
    public static CallArguments.AccessListEntry accessListEntry() {
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress("0x" + "11".repeat(20));
        entry.setStorageKeys(List.of("0x" + "00".repeat(31) + "01"));
        return entry;
    }

    /** Shapes the send paths must refuse with -32602. */
    public static Stream<Shape> rejected() {
        // eth_call refuses the last two shapes too, each with its own message.
        return Stream.concat(Stream.concat(rejectedEverywhere(), rejectedOnSendOnly()), Stream.of(
                rejected("maxPriorityFeePerGas only, no type", null, CHAIN_ID, "Type 2 transaction requires maxFeePerGas",
                        Field.MAX_PRIORITY_FEE_ONLY),
                rejected("fee caps, chainId of another chain, no type", null, "0x1f", "Invalid chainId: 31",
                        Field.FEE_CAPS)));
    }

    /** Shapes that eth_call and eth_estimateGas refuse too. */
    public static Stream<Shape> rejectedEverywhere() {
        return Stream.of(
                rejected("type 0x2 + gasPrice + fee caps", "0x2", CHAIN_ID, GAS_PRICE_WITH_FEE_CAPS,
                        Field.GAS_PRICE, Field.FEE_CAPS),
                rejected("type 0x1 + gasPrice + fee caps", "0x1", CHAIN_ID, GAS_PRICE_WITH_FEE_CAPS,
                        Field.GAS_PRICE, Field.FEE_CAPS),
                rejected("type 0x4 + gasPrice + fee caps + authorizationList", "0x4", CHAIN_ID, GAS_PRICE_WITH_FEE_CAPS,
                        Field.GAS_PRICE, Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                rejected("gasPrice + maxPriorityFeePerGas only, no type", null, CHAIN_ID, GAS_PRICE_WITH_FEE_CAPS,
                        Field.GAS_PRICE, Field.MAX_PRIORITY_FEE_ONLY),
                rejected("gasPrice + empty authorizationList, no type", null, CHAIN_ID,
                        "Set-code transaction authorization_list must not be empty",
                        Field.GAS_PRICE, Field.EMPTY_AUTHORIZATION_LIST),
                rejected("gasPrice + empty accessList, chainId 0, no type", null, "0x0",
                        "Typed transaction chainId must be between 1 and 255, got: 0",
                        Field.GAS_PRICE, Field.EMPTY_ACCESS_LIST)
        );
    }

    /** Shapes the sends refuse while eth_call and eth_estimateGas ignore {@code type} and simulate the fields. */
    public static Stream<Shape> rejectedOnSendOnly() {
        return Stream.of(
                rejected("gasPrice + authorizationList, no type", null, CHAIN_ID,
                        "both gasPrice and authorizationList specified",
                        Field.GAS_PRICE, Field.AUTHORIZATION_LIST),
                rejected("type 0x2 + gasPrice + authorizationList", "0x2", CHAIN_ID,
                        "both gasPrice and authorizationList specified",
                        Field.GAS_PRICE, Field.AUTHORIZATION_LIST),
                rejected("type 0x2 + fee caps + authorizationList", "0x2", CHAIN_ID, typeMismatch("0x2", "type 0x4"),
                        Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                rejected("type 0x1 + fee caps", "0x1", CHAIN_ID, typeMismatch("0x1", "type 0x2"),
                        Field.FEE_CAPS),
                rejected("type 0x4 + fee caps, no authorizationList", "0x4", CHAIN_ID,
                        typeMismatch("0x4", "type 0x2") + "; authorizationList is missing",
                        Field.FEE_CAPS),
                rejected("type 0x1 + gasPrice, chainId 0", "0x1", "0x0", typeMismatch("0x1", "legacy (omit type)"),
                        Field.GAS_PRICE),
                rejected("type 0x3 + gasPrice", "0x3", CHAIN_ID,
                        "Invalid transaction: Unsupported transaction type: StandardTyped[RSKIP558 (EIP-4844)]",
                        Field.GAS_PRICE)
        );
    }

    /** Shapes the send path must accept, as the type the fields imply. */
    public static Stream<Shape> accepted() {
        return Stream.of(
                accepted("fee caps + authorizationList, no type", null, TransactionType.TYPE_4,
                        Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                accepted("gasPrice + accessList, no type", null, TransactionType.TYPE_1,
                        Field.GAS_PRICE, Field.ACCESS_LIST),
                accepted("fee caps, no type", null, TransactionType.TYPE_2,
                        Field.FEE_CAPS),
                accepted("gasPrice, no type", null, TransactionType.LEGACY,
                        Field.GAS_PRICE),
                accepted("type 0x1 + gasPrice + accessList", "0x1", TransactionType.TYPE_1,
                        Field.GAS_PRICE, Field.ACCESS_LIST),
                accepted("type 0x1 + gasPrice + empty accessList", "0x1", TransactionType.TYPE_1,
                        Field.GAS_PRICE, Field.EMPTY_ACCESS_LIST),
                accepted("type 0x4 + fee caps + authorizationList", "0x4", TransactionType.TYPE_4,
                        Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                acceptedWithoutChainId("fee caps, no type, no chainId", null, TransactionType.TYPE_2,
                        Field.FEE_CAPS),
                acceptedWithoutChainId("type 0x2 + fee caps, no chainId", "0x2", TransactionType.TYPE_2,
                        Field.FEE_CAPS),
                acceptedWithoutChainId("gasPrice + accessList, no type, no chainId", null, TransactionType.TYPE_1,
                        Field.GAS_PRICE, Field.ACCESS_LIST),
                acceptedWithoutChainId("fee caps + authorizationList, no type, no chainId", null, TransactionType.TYPE_4,
                        Field.FEE_CAPS, Field.AUTHORIZATION_LIST)
        );
    }

    /** Every fee and list combination crossed with every declared type and chainId, expected type per the rules. */
    public static Stream<Shape> grid() {
        List<Set<Field>> fieldSets = List.of(
                EnumSet.of(Field.GAS_PRICE),
                EnumSet.of(Field.GAS_PRICE, Field.ACCESS_LIST),
                EnumSet.of(Field.GAS_PRICE, Field.EMPTY_ACCESS_LIST),
                EnumSet.of(Field.FEE_CAPS),
                EnumSet.of(Field.FEE_CAPS, Field.ACCESS_LIST),
                EnumSet.of(Field.FEE_CAPS, Field.EMPTY_ACCESS_LIST),
                EnumSet.of(Field.GAS_PRICE, Field.AUTHORIZATION_LIST),
                EnumSet.of(Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                EnumSet.of(Field.GAS_PRICE, Field.FEE_CAPS),
                EnumSet.of(Field.GAS_PRICE, Field.FEE_CAPS, Field.AUTHORIZATION_LIST),
                EnumSet.of(Field.FEE_CAPS, Field.ACCESS_LIST, Field.AUTHORIZATION_LIST));
        List<String> types = Arrays.asList(null, "0x0", "0x1", "0x2", "0x4");
        List<String> chainIds = Arrays.asList(null, "0x0", CHAIN_ID);
        return fieldSets.stream().flatMap(fields -> types.stream().flatMap(type -> chainIds.stream().map(chainId ->
                new Shape(fields + " type=" + type + " chainId=" + chainId, type, chainId, fields,
                        expectedSendType(type, chainId, fields), null))));
    }

    /** The type a send must produce, written out from the rules; null when the send must refuse it. */
    private static TransactionType expectedSendType(String type, String chainId, Set<Field> fields) {
        boolean gasPrice = fields.contains(Field.GAS_PRICE);
        boolean feeCaps = fields.contains(Field.FEE_CAPS);
        boolean authorizations = fields.contains(Field.AUTHORIZATION_LIST);
        boolean accessList = fields.contains(Field.ACCESS_LIST) || fields.contains(Field.EMPTY_ACCESS_LIST);
        if ("0x0".equals(type) || (gasPrice && (feeCaps || authorizations))) {
            return null;
        }
        TransactionType implied = authorizations ? TransactionType.TYPE_4
                : feeCaps ? TransactionType.TYPE_2
                : accessList ? TransactionType.TYPE_1
                : TransactionType.LEGACY;
        if (type != null && !type.equals("0x" + implied.getByteCode())) {
            return null;
        }
        return implied.isTyped() && "0x0".equals(chainId) ? null : implied;
    }

    private static String typeMismatch(String declared, String implied) {
        return "Transaction type " + declared + " does not match the fields given, which imply " + implied;
    }

    private static Shape rejected(String name, String type, String chainId, String sendError,
                                  Field first, Field... rest) {
        return new Shape(name, type, chainId, EnumSet.of(first, rest), null, sendError);
    }

    private static Shape accepted(String name, String type, TransactionType expectedType, Field first, Field... rest) {
        String chainId = expectedType == TransactionType.LEGACY ? null : CHAIN_ID;
        return new Shape(name, type, chainId, EnumSet.of(first, rest), expectedType, null);
    }

    private static Shape acceptedWithoutChainId(String name, String type, TransactionType expectedType,
                                                Field first, Field... rest) {
        return new Shape(name, type, null, EnumSet.of(first, rest), expectedType, null);
    }
}
