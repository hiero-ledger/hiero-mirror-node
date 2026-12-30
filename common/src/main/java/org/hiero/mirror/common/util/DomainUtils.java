// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.util;

import com.google.common.base.CaseFormat;
import com.google.common.primitives.Bytes;
import com.google.common.primitives.Longs;
import com.google.protobuf.ByteOutput;
import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Internal;
import com.google.protobuf.UnsafeByteOperations;
import com.hedera.services.stream.proto.HashObject;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.Key;
import com.hederahashgraph.api.proto.java.KeyList;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.TokenID;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import lombok.CustomLog;
import lombok.experimental.UtilityClass;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.converter.ObjectToStringSerializer;
import org.hiero.mirror.common.domain.DigestAlgorithm;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.ContractSlotKey;
import org.hiero.mirror.common.exception.InvalidEntityException;
import org.hiero.mirror.common.exception.ProtobufException;
import org.jspecify.annotations.Nullable;
import org.springframework.util.function.ThrowingFunction;

@CustomLog
@UtilityClass
public class DomainUtils {

    public static final byte[] EMPTY_BYTE_ARRAY = new byte[0];
    public static final ByteString EMPTY_BYTE_STRING = ByteString.EMPTY;
    public static final String HEX_PREFIX = "0x";
    public static final int EVM_ADDRESS_LENGTH = 20;
    public static final long NANOS_PER_SECOND = 1_000_000_000L;
    public static final char NULL_CHARACTER = (char) 0;
    public static final String RECOVERABLE_ERROR = "Recoverable error. ";
    public static final long TINYBARS_IN_ONE_HBAR = 100_000_000L;

    // CN's transaction.maxProtoMessageDepth plus a buffer for PBJ depth accounting and block stream wrapper messages.
    public static final int CONSENSUS_MAX_DEPTH = 50;
    public static final int MAX_DEPTH = CONSENSUS_MAX_DEPTH + 10;
    // The largest primitive key, in bytes
    public static final int MAX_PUBLIC_KEY_LENGTH = 1344;
    // This should match the default value in CN so MN doesn't reject protobuf that CN accepts.
    public static final int MAX_SIZE_ITEM = 2 * 1024 * 1024;

    private static final long MAX_SYSTEM_ENTITY_NUM = 999;
    private static final byte[] MIRROR_PREFIX = new byte[12];
    private static final int NANO_DIGITS = 9;
    private static final char NULL_REPLACEMENT = '�'; // Standard replacement character 0xFFFD
    private static final String TIMESTAMP_ZERO = "0.0";

    static {
        // Ensure it's eagerly instantiated since it is used for the conversion of JSONB data into domain objects.
        ObjectToStringSerializer.init();
    }

    /**
     * Convert bytes to hex.
     *
     * @param bytes to be converted
     * @return converted HexString
     */
    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) {
            return null;
        }

        return ArrayUtils.isNotEmpty(bytes) ? Hex.encodeHexString(bytes) : StringUtils.EMPTY;
    }

    public static byte[] getHashBytes(HashObject hashObject) {
        return toBytes(hashObject.getHash());
    }

    /**
     * A key can either be a complex key (e.g. key list or threshold key) or a primitive key (e.g. ED25519 or
     * ECDSA_SECP256K1). If the protobuf encoding of a Key is a single primitive key or a complex key with exactly one
     * primitive key within it, return the key as a String with lowercase hex encoding. A primitive key longer than
     * {@link #MAX_PUBLIC_KEY_LENGTH} bytes returns null, since it cannot be indexed.
     *
     * @param protobufKey the protobuf encoding of a Key
     * @return public key as a string in hex encoding, or null
     */
    public static String getPublicKey(@Nullable byte[] protobufKey) {
        try {
            if (ArrayUtils.isEmpty(protobufKey)) {
                return null;
            }

            final var key = parseProtobuf(protobufKey, Key::parseFrom);
            byte[] primitiveKey = getPublicKey(key, 1);
            if (primitiveKey != null && primitiveKey.length > MAX_PUBLIC_KEY_LENGTH) {
                log.warn(
                        "Ignoring public key of {} bytes, exceeds the maximum of {} bytes",
                        primitiveKey.length,
                        MAX_PUBLIC_KEY_LENGTH);
                return null;
            }

            return bytesToHex(primitiveKey);
        } catch (Exception e) {
            log.error("Unable to parse protobuf Key", e);
            return null;
        }
    }

    @SuppressWarnings({"deprecation", "java:S1168"})
    private static byte[] getPublicKey(Key key, int depth) {
        // We don't support searching for primitive keys at multiple levels since the REST API matches by hex prefix
        if (depth > 2) {
            return null;
        }

        return switch (key.getKeyCase()) {
            case ECDSA_384 -> toBytes(key.getECDSA384());
            case ECDSA_SECP256K1 -> toBytes(key.getECDSASecp256K1());
            case ED25519 -> toBytes(key.getEd25519());
            case KEYLIST -> getPublicKey(key.getKeyList(), depth);
            case RSA_3072 -> toBytes(key.getRSA3072());
            case THRESHOLDKEY -> getPublicKey(key.getThresholdKey().getKeys(), depth);
            default -> null;
        };
    }

    @SuppressWarnings("java:S1168")
    private static byte[] getPublicKey(KeyList keyList, int depth) {
        List<Key> keys = keyList.getKeysList();
        if (keys.size() == 1) {
            return getPublicKey(keys.get(0), depth + 1);
        }
        return null;
    }

    /**
     * Converts time in (second, nanos) to time in only nanos.
     */
    public static long convertToNanos(long second, long nanos) {
        try {
            return Math.addExact(Math.multiplyExact(second, NANOS_PER_SECOND), nanos);
        } catch (ArithmeticException e) {
            log.error("Long overflow when converting time to nanos timestamp : {}s {}ns", second, nanos);
            throw e;
        }
    }

    /**
     * Converts time in (second, nanos) to time in only nanos, with a fallback if overflow: If positive overflow, return
     * the max time in the future (Long.MAX_VALUE). If negative overflow, return the max time in the past
     * (Long.MIN_VALUE).
     */
    public static long convertToNanosMax(long second, long nanos) {
        try {
            return convertToNanos(second, nanos);
        } catch (ArithmeticException ex) {
            return second >= 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
    }

    /**
     * Converts instant to time in only nanos, with a fallback if overflow: If positive overflow, return the max time in
     * the future (Long.MAX_VALUE). If negative overflow, return the max time in the past (Long.MIN_VALUE).
     */
    public static long convertToNanosMax(Instant instant) {
        if (instant == null) {
            instant = Instant.EPOCH;
        }

        return convertToNanosMax(instant.getEpochSecond(), instant.getNano());
    }

    public static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance(DigestAlgorithm.SHA_256.getName());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not found", e);
        }
    }

    public static MessageDigest createSha384Digest() {
        try {
            return MessageDigest.getInstance(DigestAlgorithm.SHA_384.getName());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-384 algorithm not found", e);
        }
    }

    public boolean isSystemEntity(EntityId entityId) {
        return !EntityId.isEmpty(entityId) && entityId.getNum() <= MAX_SYSTEM_ENTITY_NUM;
    }

    /**
     * Pad a byte array with leading zeros to a given length.
     *
     * @param bytes  the byte array to pad
     * @param length the length to pad to
     */
    public static byte[] leftPadBytes(byte[] bytes, int length) {
        if (bytes == null) {
            return EMPTY_BYTE_ARRAY;
        }

        int paddingSize = length - bytes.length;
        if (paddingSize <= 0) {
            return bytes;
        }

        final var leftPaddedBytes = new byte[length];
        System.arraycopy(bytes, 0, leftPaddedBytes, paddingSize, bytes.length);
        return leftPaddedBytes;
    }

    public static void logRecoverableError(String message, Object... args) {
        log.error(RECOVERABLE_ERROR + message, args);
    }

    public static long now() {
        return convertToNanosMax(Instant.now());
    }

    /**
     * Convert Timestamp to a Long type timeStampInNanos
     */
    public static Long timeStampInNanos(Timestamp timestamp) {
        try {
            if (timestamp == null) {
                return null;
            }
            return Math.addExact(Math.multiplyExact(timestamp.getSeconds(), NANOS_PER_SECOND), timestamp.getNanos());
        } catch (ArithmeticException e) {
            throw new ArithmeticException("Long overflow when converting Timestamp to nanos timestamp: " + timestamp);
        }
    }

    public static Long timestampInNanosMax(Timestamp timestamp) {
        if (timestamp == null) {
            return null;
        }
        return convertToNanosMax(timestamp.getSeconds(), timestamp.getNanos());
    }

    public static boolean isSmallint(int value) {
        return value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
    }

    public static int toSmallint(int value) {
        if (value > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (value < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return value;
    }

    public static Integer toSmallint(Integer value) {
        return value == null ? null : toSmallint(value.intValue());
    }

    /**
     * Cleans a string of invalid characters that would cause it to fail when inserted into the database. In particular,
     * PostgreSQL does not allow the null character (0x0000) to be inserted.
     *
     * @param input string containing potentially invalid characters
     * @return the cleaned string
     */
    public static String sanitize(String input) {
        return StringUtils.isNotEmpty(input) ? input.replace(NULL_CHARACTER, NULL_REPLACEMENT) : input;
    }

    /**
     * This method converts a protobuf ByteString into a byte array. Optimization is done in case the input is a
     * LiteralByteString to not make a copy of the underlying array and return it as is. This is okay for our purposes
     * since we never modify the array and just directly store it in the database.
     * <p>
     * If the ByteString is smaller than the estimated size to allocate an UnsafeByteOutput object, copy the array
     * regardless since we'd be allocating a similar amount of memory either way.
     *
     * @param byteString to convert
     * @return bytes extracted from the ByteString
     */
    @SuppressWarnings("java:S1168")
    public static byte[] toBytes(ByteString byteString) {
        if (byteString == null) {
            return null;
        }

        if (EMPTY_BYTE_STRING.equals(byteString)) {
            return Internal.EMPTY_BYTE_ARRAY;
        }

        try {
            if (UnsafeByteOutput.supports(byteString)) {
                UnsafeByteOutput byteOutput = new UnsafeByteOutput();
                UnsafeByteOperations.unsafeWriteTo(byteString, byteOutput);
                return byteOutput.bytes;
            }
        } catch (IOException e) {
            log.warn("Unsafe retrieval of bytes failed", e);
        }

        return byteString.toByteArray();
    }

    public static ByteString fromBytes(byte[] bytes) {
        if (bytes == null) {
            return null;
        }

        return UnsafeByteOperations.unsafeWrap(bytes);
    }

    public static EntityId fromEvmAddress(byte[] evmAddress) {
        final var commonProperties = CommonProperties.getInstance();

        try {
            if (isLongZeroAddress(evmAddress)) {
                final var num = Longs.fromByteArray(Arrays.copyOfRange(evmAddress, 12, 20));
                return EntityId.of(commonProperties.getShard(), commonProperties.getRealm(), num);
            }
        } catch (InvalidEntityException ex) {
            log.debug("Failed to parse long zero evm address into EntityId", ex);
        }
        return null;
    }

    public static EntityId fromTrimmedEvmAddress(final byte[] evmAddress) {
        if (evmAddress == null || evmAddress.length > EVM_ADDRESS_LENGTH) {
            return null;
        } else if (evmAddress.length == EVM_ADDRESS_LENGTH) {
            return fromEvmAddress(evmAddress);
        }

        var padding = new byte[EVM_ADDRESS_LENGTH - evmAddress.length];

        return fromEvmAddress(Bytes.concat(padding, evmAddress));
    }

    public static ContractSlotKey normalize(ContractSlotKey slotKey) {
        var key = slotKey.key();
        var normalizedBytes = DomainUtils.trim(DomainUtils.toBytes(key));
        if (normalizedBytes.length == key.size()) {
            return slotKey;
        }

        return new ContractSlotKey(slotKey.slotId(), DomainUtils.fromBytes(normalizedBytes));
    }

    /**
     * Parses protobuf-encoded data with hardened limits on nesting depth and total size.
     *
     * @param protobufBytes the encoded data; must be a {@code byte[]}, {@link ByteString}, {@link InputStream},
     *                      or {@code null}
     * @param parser        the parsing function to apply to the configured stream, usually a method reference such as
     *                      {@code MyMessage::parseFrom}
     * @param <T>           the type of the parsed message
     * @return the parsed protobuf message
     */
    public static <T> T parseProtobuf(Object protobufBytes, ThrowingFunction<CodedInputStream, T> parser) {
        return parseProtobuf(protobufBytes, parser, MAX_SIZE_ITEM);
    }

    /**
     * Parses protobuf-encoded data with hardened limits on nesting depth and total size.
     *
     * @param protobufBytes the encoded data; must be a {@code byte[]}, {@link ByteString}, {@link InputStream},
     *                      or {@code null}
     * @param parser        the parsing function to apply to the configured stream, usually a method reference such as
     *                      {@code MyMessage::parseFrom}
     * @param maxSize       the maximum number of bytes to parse before throwing an error
     * @param <T>           the type of the parsed message
     * @return the parsed protobuf message
     */
    public static <T> T parseProtobuf(Object protobufBytes, ThrowingFunction<CodedInputStream, T> parser, int maxSize) {
        final var codedInputStream = switch (protobufBytes) {
            case null -> ByteString.EMPTY.newCodedInput();
            case byte[] bytes -> CodedInputStream.newInstance(bytes);
            case ByteString bytes -> bytes.newCodedInput();
            case InputStream inputStream -> CodedInputStream.newInstance(inputStream);
            default -> throw new IllegalStateException("Unexpected type: " + protobufBytes.getClass());
        };

        codedInputStream.setRecursionLimit(MAX_DEPTH);
        codedInputStream.setSizeLimit(maxSize);
        return parser.apply(codedInputStream, ProtobufException::new);
    }

    public static byte[] trim(final byte[] data) {
        if (ArrayUtils.isEmpty(data)) {
            return data;
        }

        int i = 0;
        for (; i < data.length; i++) {
            if (data[i] != 0) {
                break;
            }
        }

        if (i == 0) {
            return data;
        }

        if (i == data.length) {
            return ArrayUtils.EMPTY_BYTE_ARRAY;
        }

        return ArrayUtils.subarray(data, i, data.length);
    }

    public static ByteString trim(final ByteString data) {
        if (data == null || data.isEmpty() || data.byteAt(0) != 0) {
            return data;
        }

        final byte[] value = DomainUtils.toBytes(data);
        final byte[] trimmed = trim(value);

        return trimmed == value ? data : DomainUtils.fromBytes(trimmed);
    }

    public static BytesValue trim(final BytesValue data) {
        if (data == null) {
            return null;
        }

        final var value = data.getValue();
        final var trimmed = trim(value);

        return trimmed == value ? data : BytesValue.of(trimmed);
    }

    public static byte[] toEvmAddress(ContractID contractId) {
        if (contractId == null || ContractID.getDefaultInstance().equals(contractId)) {
            throw new InvalidEntityException("Invalid ContractID");
        }

        if (contractId.getContractCase() == ContractID.ContractCase.EVM_ADDRESS) {
            return toBytes(contractId.getEvmAddress());
        }

        return toEvmAddress(contractId.getContractNum());
    }

    public static byte[] toEvmAddress(AccountID accountId) {
        if (accountId == null) {
            throw new InvalidEntityException("Invalid accountId");
        }

        return toEvmAddress(accountId.getAccountNum());
    }

    public static byte[] toEvmAddress(TokenID tokenId) {
        if (tokenId == null) {
            throw new InvalidEntityException("Invalid tokenID");
        }
        return toEvmAddress(tokenId.getTokenNum());
    }

    public static byte[] toEvmAddress(EntityId contractId) {
        if (contractId != EntityId.ZERO && EntityId.isEmpty(contractId)) {
            throw new InvalidEntityException("Empty contractId");
        }

        return toEvmAddress(contractId.getNum());
    }

    public static byte[] toEvmAddress(long num) {
        return Bytes.concat(MIRROR_PREFIX, Longs.toByteArray(num));
    }

    /**
     * Canonical integer 0 is {@code "0x0"} and encodes as an empty RLP string. A payload that starts with {@code 0x00}
     * keeps those bytes, so an empty chain id and a chain id of {@code 0x00} do not collapse.
     */
    public static String toHexQuantity(final byte[] data) {
        if (ArrayUtils.isEmpty(data)) {
            return HEX_PREFIX + "0";
        }
        if (data[0] == 0) {
            return toHex(data);
        }
        return HEX_PREFIX + new BigInteger(1, data).toString(16);
    }

    private static String toHex(final byte[] data) {
        return HEX_PREFIX + HexFormat.of().formatHex(data);
    }

    public static byte[] fromHexQuantity(final String hex) {
        final var stripped = stripHexPrefix(hex);
        if (stripped.isEmpty() || stripped.equals("0")) {
            return ArrayUtils.EMPTY_BYTE_ARRAY;
        }
        return HexFormat.of().parseHex(stripped.length() % 2 != 0 ? "0" + stripped : stripped);
    }

    private static String stripHexPrefix(final String hex) {
        return hex.startsWith(HEX_PREFIX) ? hex.substring(HEX_PREFIX.length()) : hex;
    }

    public static boolean isLongZeroAddress(byte[] evmAddress) {
        if (evmAddress == null || evmAddress.length != EVM_ADDRESS_LENGTH) {
            return false;
        }

        return Arrays.equals(MIRROR_PREFIX, 0, 12, evmAddress, 0, 12);
    }

    public static String toSnakeCase(final String text) {
        if (StringUtils.isBlank(text)) {
            return text;
        }
        return CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, text);
    }

    public String toTimestamp(long timestamp) {
        if (timestamp == 0) {
            return TIMESTAMP_ZERO;
        }

        var timestampString = StringUtils.leftPad(String.valueOf(timestamp), NANO_DIGITS + 1, '0');
        return new StringBuilder(timestampString)
                .insert(timestampString.length() - NANO_DIGITS, '.')
                .toString();
    }

    static class UnsafeByteOutput extends ByteOutput {

        static final short SIZE = 12 + 4; // Size of the object header plus a compressed object reference to bytes field
        private static final Class<?> SUPPORTED_CLASS;

        static {
            try {
                SUPPORTED_CLASS = Class.forName(ByteString.class.getName() + "$LiteralByteString");
            } catch (ClassNotFoundException e) {
                throw new ProtobufException(
                        String.format("Unable to locate class=%s", ByteString.class.getName() + "$LiteralByteString"));
            }
        }

        private byte[] bytes;

        private static boolean supports(ByteString byteString) {
            return byteString.size() > UnsafeByteOutput.SIZE
                    && byteString.getClass() == UnsafeByteOutput.SUPPORTED_CLASS;
        }

        @Override
        public void write(byte value) throws IOException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            this.bytes = bytes;
        }

        @Override
        public void writeLazy(byte[] bytes, int offset, int length) throws IOException {
            this.bytes = bytes;
        }

        @Override
        public void write(ByteBuffer value) throws IOException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeLazy(ByteBuffer value) throws IOException {
            throw new UnsupportedOperationException();
        }
    }
}
