// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.util;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import java.io.IOException;
import org.hiero.hapi.fees.FeeScheduleUtils;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.jspecify.annotations.NullMarked;

/**
 * Protobuf codec for the simple fee schedule, file 0.0.113. Parsing keeps an unknown transaction-type ordinal, and
 * {@code name()} returns {@code UNRECOGNIZED} for every such ordinal. {@link FeeScheduleUtils#isValid} compares those
 * names, so two unknown transaction types in one service fail validation even though the bytes are valid protobuf.
 * That rejection is a {@link ParseException}. Callers that walk back to an older file on {@link ParseException} then
 * retry. The stored bytes are left unchanged.
 */
@NullMarked
public final class SimpleFeeScheduleCodec implements Codec<FeeSchedule> {

    public static final SimpleFeeScheduleCodec INSTANCE = new SimpleFeeScheduleCodec();

    private static final Codec<FeeSchedule> DELEGATE = FeeSchedule.PROTOBUF;

    private SimpleFeeScheduleCodec() {}

    @Override
    public FeeSchedule parse(
            final ReadableSequentialData input,
            final boolean strictMode,
            final boolean parseUnknownFields,
            final int maxDepth,
            final int maxSize)
            throws ParseException {
        final var schedule = DELEGATE.parse(input, true, false, maxDepth, maxSize);
        if (!FeeScheduleUtils.isValid(schedule)) {
            throw new ParseException("Simple fee schedule failed validation");
        }
        return schedule;
    }

    @Override
    public void write(final FeeSchedule item, final WritableSequentialData output) throws IOException {
        DELEGATE.write(item, output);
    }

    @Override
    public int measure(final ReadableSequentialData input) throws ParseException {
        return DELEGATE.measure(input);
    }

    @Override
    public int measureRecord(final FeeSchedule item) {
        return DELEGATE.measureRecord(item);
    }

    @Override
    public boolean fastEquals(final FeeSchedule item, final ReadableSequentialData input) throws ParseException {
        return DELEGATE.fastEquals(item, input);
    }

    @Override
    public FeeSchedule getDefaultInstance() {
        return DELEGATE.getDefaultInstance();
    }
}
