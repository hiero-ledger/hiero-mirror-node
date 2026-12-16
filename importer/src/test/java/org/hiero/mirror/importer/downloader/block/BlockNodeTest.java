// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.importer.downloader.block.BlockNode.CLOSE_METRIC_NAME;
import static org.hiero.mirror.importer.downloader.block.BlockNode.ERROR_METRIC_NAME;
import static org.hiero.mirror.importer.downloader.block.BlockNode.STREAM_DURATION_METRIC_NAME;
import static org.hiero.mirror.importer.downloader.block.BlockNodeTestUtils.singleEndpointProperties;
import static org.hiero.mirror.importer.downloader.block.BlockNodeTestUtils.singleServiceEndpoint;
import static org.hiero.mirror.importer.reader.block.BlockStreamTestUtils.toParsed;
import static org.hiero.mirror.importer.reader.block.BlockStreamTestUtils.toUnparsed;
import static org.hiero.mirror.importer.reader.block.BlockStreamTestUtils.withUnknownField;

import com.asarkar.grpc.test.GrpcCleanupExtension;
import com.asarkar.grpc.test.Resources;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.protobuf.ByteString;
import com.hedera.hapi.block.stream.output.protoc.BlockHeader;
import com.hedera.hapi.block.stream.protoc.BlockItem;
import io.grpc.BindableService;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.BlockingClientCall;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.SneakyThrows;
import org.hiero.block.api.protoc.BlockNodeServiceGrpc;
import org.hiero.block.api.protoc.BlockRange;
import org.hiero.block.api.protoc.BlockStreamSubscribeServiceGrpc;
import org.hiero.block.api.protoc.ServerStatusDetailRequest;
import org.hiero.block.api.protoc.ServerStatusDetailResponse;
import org.hiero.block.api.protoc.SubscribeStreamRequest;
import org.hiero.block.api.protoc.SubscribeStreamResponse;
import org.hiero.block.internal.protoc.BlockItemSetUnparsed;
import org.hiero.block.internal.protoc.SubscribeStreamResponseUnparsed;
import org.hiero.mirror.common.domain.node.RegisteredServiceEndpoint.BlockNodeApi;
import org.hiero.mirror.common.domain.transaction.BlockFile;
import org.hiero.mirror.importer.downloader.block.simulator.BlockGenerator;
import org.hiero.mirror.importer.downloader.block.simulator.BlockNodeSimulator;
import org.hiero.mirror.importer.exception.BlockStreamException;
import org.hiero.mirror.importer.reader.block.BlockStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.ThrowingConsumer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.util.unit.DataSize;

@ExtendWith({GrpcCleanupExtension.class, OutputCaptureExtension.class})
final class BlockNodeTest extends BlockNodeTestBase {

    private static final BiFunction<BlockStream, String, Boolean> IGNORE = (_, _) -> false;
    private static final BiConsumer<String, BlockingClientCall<?, ?>> NOOP_GRPC_BUFFER_DISPOSER = (_, _) -> {};
    private static final MethodDescriptor.Marshaller<byte[]> RAW_MARSHALLER = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(final byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        @SneakyThrows
        public byte[] parse(final InputStream stream) {
            return stream.readAllBytes();
        }
    };
    private static final String SERVER = "test1";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private BlockNodeProperties blockNodeProperties;
    private BlockNodeSimulator blockNodeSimulator;
    private BlockNode node;
    private StreamProperties streamProperties;

    @BeforeEach
    void setup() {
        blockNodeProperties = BlockNodeTestUtils.singleEndpointProperties(SERVER);
        streamProperties = new StreamProperties();
        node = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeProperties,
                streamProperties);
    }

    @AfterEach
    void cleanup() {
        if (blockNodeSimulator != null) {
            blockNodeSimulator.close();
        }

        if (node != null) {
            node.close();
        }
    }

    @Test
    void compare() {
        // given
        final var first = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeProperties("localhost", 100, 0),
                streamProperties);
        final var second = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeProperties("localhost", 101, 0),
                streamProperties);
        final var third = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeProperties("peer", 99, 0),
                streamProperties);
        final var forth = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeProperties("localhost", 50, 1),
                streamProperties);

        // when
        final var all = Stream.of(forth, third, second, first).sorted().toList();

        // then
        assertThat(all).containsExactly(first, second, third, forth);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            20, 20
            50, 50
            100, 100
            19,
            101,
            -1, 20
            """)
    void getBlockOrEarliest(long blockNumber, Long expected, Resources resources) {
        // given
        runBlockNodeService(resources, () -> serverStatusDetailResponse(20, 100));

        // when, then
        assertThat(node.getBlockOrEarliest(blockNumber)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            3, 3
            12, 12
            7,
            -1, 0
            """)
    void getBlockOrEarliestWithGap(long blockNumber, Long expected, Resources resources) {
        // given the ranges [0, 5] and [10, 20], sent out of order since a node may return them in any order
        runBlockNodeService(resources, () -> serverStatusDetailResponse(10, 20, 0, 5));

        // when, then
        assertThat(node.getBlockOrEarliest(blockNumber)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            0, 0
            7, 7
            15, 15
            16,
            -1, 0
            """)
    void getBlockOrEarliestWithOverlap(long blockNumber, Long expected, Resources resources) {
        // given the overlapping ranges [5, 15] and [0, 10], sent out of order
        runBlockNodeService(resources, () -> serverStatusDetailResponse(5, 15, 0, 10));

        // when, then
        assertThat(node.getBlockOrEarliest(blockNumber)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            0, -1
            -1, 5
            10, 5
            """)
    void getBlockOrEarliestSkipsMalformedRange(long rangeStart, long rangeEnd, Resources resources) {
        // given a malformed range alongside a valid [20, 100] one
        runBlockNodeService(resources, () -> serverStatusDetailResponse(rangeStart, rangeEnd, 20, 100));

        // when, then the malformed range is ignored and the valid one is still honored
        assertThat(node.getBlockOrEarliest(50)).isEqualTo(50L);
        assertThat(node.getBlockOrEarliest(-1)).isEqualTo(20L);
        assertThat(node.getBlockOrEarliest(15)).isNull();
    }

    @Test
    void getBlockOrEarliestExcludesUnusedDetails(final Resources resources) {
        // given
        final var requests = new ArrayList<ServerStatusDetailRequest>();
        final var service = new BlockNodeServiceGrpc.BlockNodeServiceImplBase() {
            @Override
            public void serverStatusDetail(
                    final ServerStatusDetailRequest request,
                    final StreamObserver<ServerStatusDetailResponse> responseObserver) {
                requests.add(request);
                responseObserver.onNext(serverStatusDetailResponse(20, 100));
                responseObserver.onCompleted();
            }
        };
        startServer(resources, service);

        // when
        assertThat(node.getBlockOrEarliest(50)).isEqualTo(50L);

        // then
        assertThat(requests)
                .containsExactly(ServerStatusDetailRequest.newBuilder()
                        .setExcludeStoredRanges(true)
                        .setExcludeVersions(true)
                        .build());
    }

    @Test
    void getBlockOrEarliestFromEmptyBlockNode(Resources resources) {
        // given
        runBlockNodeService(resources, ServerStatusDetailResponse::getDefaultInstance);

        // when, then
        assertThat(node.getBlockOrEarliest(0)).isNull();
        assertThat(node.getBlockOrEarliest(-1)).isNull();
    }

    @Test
    void getBlockOrEarliestOnError(Resources resources) {
        // given
        runBlockNodeService(resources, List.of(new StatusException(Status.INTERNAL)));

        // when, then
        assertThat(node.getBlockOrEarliest(50)).isNull();
        assertThat(node.isActive()).isTrue();
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isOne();
    }

    @Test
    void getBlockOrEarliestOnErrorDeactivatesAfterMaxSubscribeAttempts(final Resources resources) {
        // given
        final int maxSubscribeAttempts = streamProperties.getMaxAttempts();
        final var errors = new ArrayList<>();
        for (int i = 0; i < maxSubscribeAttempts; i++) {
            errors.add(new StatusException(Status.INTERNAL));
        }

        runBlockNodeService(resources, errors);

        // when, then
        for (int i = 0; i < maxSubscribeAttempts; i++) {
            assertThat(node.isActive()).isTrue();
            assertThat(node.getBlockOrEarliest(50)).isNull();
        }

        assertThat(node.isActive()).isFalse();
    }

    @Test
    void getBlockOrEarliestOnInactiveNodeKeepsReadmitTime(
            final CapturedOutput capturedOutput, final Resources resources) {
        // given the node is deactivated by an unreachable status call
        final var unavailable = new StatusException(Status.UNAVAILABLE);
        runBlockNodeService(resources, List.of(unavailable, unavailable));
        assertThat(node.getBlockOrEarliest(50)).isNull();
        assertThat(node.isActive()).isFalse();

        final var readmitDelay = streamProperties.getReadmitDelay();
        final var now = Instant.now();
        try (var mockedInstant = Mockito.mockStatic(Instant.class, Mockito.CALLS_REAL_METHODS)) {
            // when the inactive node fails again halfway through the readmit delay
            mockedInstant.when(Instant::now).thenReturn(now.plus(readmitDelay.dividedBy(2)));
            assertThat(node.getBlockOrEarliest(50)).isNull();

            // then it's readmitted after the original readmit delay
            mockedInstant.when(Instant::now).thenReturn(now.plus(readmitDelay).plusSeconds(1));
            assertThat(node.tryReadmit(false).isActive()).isTrue();
        }

        assertThat(capturedOutput.getAll()).containsOnlyOnce("Marking connection to " + node + " as inactive");
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isEqualTo(2);
    }

    @Test
    void getBlockOrEarliestAndStreamErrorsShareCount(final Resources resources) {
        // given status errors one less than max subscribe attempts, interrupted by a successful status call
        final int maxSubscribeAttempts = streamProperties.getMaxAttempts();
        final var responses = new ArrayList<Object>();
        for (int i = 0; i < maxSubscribeAttempts - 1; i++) {
            responses.add(new StatusException(Status.INTERNAL));
        }

        responses.add(serverStatusDetailResponse(20, 100));
        final var server = runBlockNodeService(resources, responses);
        for (int i = 0; i < maxSubscribeAttempts - 1; i++) {
            assertThat(node.getBlockOrEarliest(50)).isNull();
        }

        assertThat(node.getBlockOrEarliest(50)).isEqualTo(50L);
        assertThat(node.isActive()).isTrue();

        // when streaming fails once
        stopServer(server);
        runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);

        // then
        assertThat(node.isActive()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.Code.class,
            names = {"PERMISSION_DENIED", "UNAUTHENTICATED", "UNAVAILABLE", "UNIMPLEMENTED"})
    void getBlockOrEarliestUnreachableOrRejected(final Status.Code code, final Resources resources) {
        // given
        runBlockNodeService(resources, List.of(new StatusException(Status.fromCode(code))));

        // when, then
        assertThat(node.getBlockOrEarliest(50)).isNull();
        assertThat(node.isActive()).isFalse();
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isOne();
    }

    @Test
    void getBlockOrEarliestTimeout(Resources resources) {
        // given
        streamProperties.setResponseTimeout(Duration.ofMillis(1));
        runBlockNodeService(resources, () -> {
            try {
                Thread.sleep(20);
                return serverStatusDetailResponse(20, 100);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        });

        // when, then
        assertThat(node.getBlockOrEarliest(50)).isNull();
        assertThat(node.isActive()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            20, true
            100, true
            19, false
            101, false
            """)
    void hasBlock(final long blockNumber, final boolean expected, final Resources resources) {
        // given
        runBlockNodeService(resources, () -> serverStatusDetailResponse(20, 100));

        // when, then
        assertThat(node.hasBlock(blockNumber)).isEqualTo(expected);
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.Code.class,
            names = {"INTERNAL", "UNAVAILABLE", "UNIMPLEMENTED"})
    void hasBlockOnErrorDoesNotDeactivate(final Status.Code code, final Resources resources) {
        // given
        runBlockNodeService(resources, List.of(new StatusException(Status.fromCode(code))));

        // when, then
        assertThatThrownBy(() -> node.hasBlock(50))
                .isInstanceOf(StatusRuntimeException.class)
                .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                .isEqualTo(code);
        assertThat(node.isActive()).isTrue();
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isZero();
    }

    @Test
    void isActive() {
        assertThat(node.isActive()).isTrue();
    }

    @Test
    void onError(Resources resources) {
        // given
        assertThat(node.isActive()).isTrue();
        var server = runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));

        // when fails twice in a row, the node should still be active
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                    .isInstanceOf(BlockStreamException.class)
                    .hasMessageContaining("Received status NOT_AVAILABLE from " + node);
            assertThat(node.isActive()).isTrue();
        }

        // when stream succeeds, the node is active and the error count is reset
        stopServer(server);
        server = runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.SUCCESS)));
        node.streamBlocks(0, null, IGNORE, TIMEOUT);
        assertThat(node.isActive()).isTrue();

        // when fails three times in a row
        stopServer(server);
        runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                    .isInstanceOf(BlockStreamException.class)
                    .hasMessageContaining("Received status NOT_AVAILABLE from " + node);
            boolean expected = i < 2;
            assertThat(node.isActive()).isEqualTo(expected);
        }
    }

    @Test
    void probeBlock(final Resources resources) {
        // given
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(fullBlockResponses(0)));

        // when
        final var streamed = new ArrayList<BlockStream>();
        node.probeBlock(0, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed).hasSize(1).first().satisfies(blockStream -> assertBlockStream(blockStream, 0));
        assertThat(meterRegistry.find(CLOSE_METRIC_NAME).counters()).isEmpty();
        assertThat(meterRegistry.find(STREAM_DURATION_METRIC_NAME).timers()).isEmpty();
    }

    @Test
    void probeBlockFailureDoesNotDeactivate(final Resources resources) {
        // given
        runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));

        // when the probe fails more times than the max subscribe attempts
        for (int i = 0; i < streamProperties.getMaxAttempts() + 1; i++) {
            assertThatThrownBy(() -> node.probeBlock(0, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
        }

        // then
        assertThat(node.isActive()).isTrue();
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isZero();
        assertThat(meterRegistry.find(CLOSE_METRIC_NAME).counters()).isEmpty();
    }

    @Test
    void probeBlockSuccessDoesNotResetErrors(final Resources resources) {
        // given streaming fails one less than the max subscribe attempts
        var server = runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));
        for (int i = 0; i < streamProperties.getMaxAttempts() - 1; i++) {
            assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                    .isInstanceOf(BlockStreamException.class);
        }

        // when a probe succeeds
        stopServer(server);
        server = runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(fullBlockResponses(0)));
        node.probeBlock(0, IGNORE, TIMEOUT);

        // then streaming fails once more and the node becomes inactive
        stopServer(server);
        runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
        assertThat(node.isActive()).isFalse();
    }

    @Test
    void stream(Resources resources) {
        // given
        var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0))),
                subscribeStreamResponse(blockItemSet()),
                subscribeStreamResponse(blockItemSet(eventHeader(), blockProof())),
                subscribeStreamResponse(0),
                subscribeStreamResponse(blockItemSet(blockHead(1), eventHeader(), blockProof())),
                subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        var streamed = new ArrayList<BlockStream>();
        node.streamBlocks(0, null, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed)
                .hasSize(2)
                .satisfies(
                        blocks -> assertBlockStream(blocks.getFirst(), 0),
                        blocks -> assertBlockStream(blocks.getLast(), 1));
        assertThat(meterRegistry.find(STREAM_DURATION_METRIC_NAME).timers())
                .singleElement()
                .satisfies(timer -> {
                    assertThat(timer.getId().getTag("block_node")).isEqualTo(getSubscribeStreamEndpoint());
                    assertThat(timer.count()).isEqualTo(2);
                });
    }

    @Test
    void streamDurationStartsAtBlockHeader(final Resources resources) {
        // given the block node pauses between the block header and the rest of the block
        final var pause = Duration.ofMillis(200);
        runBlockStreamSubscribeService(resources, responseObserver -> {
            responseObserver.onNext(subscribeStreamResponse(blockItemSet(blockHead(0))));
            Uninterruptibles.sleepUninterruptibly(pause);
            responseObserver.onNext(subscribeStreamResponse(blockItemSet(eventHeader(), blockProof())));
            responseObserver.onNext(subscribeStreamResponse(0));
            responseObserver.onCompleted();
        });

        // when
        node.streamBlocks(0, null, IGNORE, TIMEOUT);

        // then
        final var timer = meterRegistry.get(STREAM_DURATION_METRIC_NAME).timer();
        assertThat(timer.count()).isOne();
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(pause.toMillis());
    }

    @Test
    void streamStatusCode(Resources resources) {
        // given
        var responses = List.of(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessage("Received status NOT_AVAILABLE from " + node);
    }

    @Test
    void streamBlockEndNothing(final CapturedOutput capturedOutput, final Resources resources) {
        // given
        final var responses = List.of(subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        node.streamBlocks(0, null, IGNORE, TIMEOUT);

        // then
        assertThat(capturedOutput.getAll())
                .contains("Received end-of-block message for block 1 while there's no pending block items");
    }

    @Test
    void streamBlockNumberMismatch(final CapturedOutput capturedOutput, final Resources resources) {
        // given
        final var responses =
                List.of(subscribeStreamResponse(blockItemSet(blockHead(0), eventHeader())), subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        node.streamBlocks(0, null, IGNORE, TIMEOUT);

        // then
        assertThat(capturedOutput.getAll()).contains("Block number mismatch in BlockHeader(0) and EndOfBlock(1)");
    }

    @Test
    void streamBlockNumberMismatchUsesHeaderNumber(final Resources resources) {
        // given
        final var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0), eventHeader(), blockProof())),
                subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        final var streamed = new ArrayList<BlockStream>();
        node.streamBlocks(0, null, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed).singleElement().satisfies(blockStream -> assertBlockStream(blockStream, 0));
    }

    @Test
    void streamFirstBlockNumberNotRequested(final Resources resources) {
        // given
        final var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(5), eventHeader(), blockProof())),
                subscribeStreamResponse(5));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));
        final var streamed = new ArrayList<BlockStream>();

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, accumulate(streamed), TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessageContaining("First block has incorrect block number: received 5, expected 0");
        assertThat(streamed).isEmpty();
    }

    @Test
    void streamLaterBlockNotChecked(final Resources resources) {
        // given only the first block is bound to the requested start block number
        final var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(3), eventHeader(), blockProof())),
                subscribeStreamResponse(3),
                subscribeStreamResponse(blockItemSet(blockHead(7), eventHeader(), blockProof())),
                subscribeStreamResponse(7));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));
        final var streamed = new ArrayList<BlockStream>();

        // when
        node.streamBlocks(3, null, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed).hasSize(2);
    }

    @Test
    void streamIncorrectFirstBlockItem(Resources resources) {
        // given
        var responses = List.of(subscribeStreamResponse(blockItemSet(eventHeader(), blockProof())));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessage("Incorrect first block item case EVENT_HEADER");
    }

    @Test
    void streamWhenPreviousBlockPending(final Resources resources) {
        // given
        var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0), eventHeader())),
                subscribeStreamResponse(blockItemSet(blockHead(1))));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessage("Received block items of a new block while the previous block is still pending");
        assertThat(meterRegistry.find(STREAM_DURATION_METRIC_NAME).timers()).isEmpty();
    }

    @Test
    void streamMoreThanOneBlockItemWhenFirstIsRecordFileItem(Resources resources) {
        // given
        var responses = List.of(subscribeStreamResponse(blockItemSet(recordFileItem(), blockHead(0))));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessage("Incorrect first block item case RECORD_FILE");
    }

    @Test
    void streamOnError(Resources resources) {
        // given
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromError(new RuntimeException("oops")));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasCauseInstanceOf(StatusException.class);
        assertCloseReason("error");
    }

    @Test
    void streamUnreachable(final Resources resources) {
        // given
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromError(new StatusException(Status.UNAVAILABLE)));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasCauseInstanceOf(StatusException.class);
        assertThat(node.isActive()).isFalse();
        assertCloseReason("unreachable");
    }

    @Test
    void streamRejected(final Resources resources) {
        // given
        runBlockStreamSubscribeService(
                resources, ResponsesOrError.fromError(new StatusException(Status.UNIMPLEMENTED)));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
        assertThat(node.isActive()).isFalse();
        assertCloseReason("rejected");
    }

    @Test
    void streamUnavailableAfterResponse(final Resources resources) {
        // given
        runBlockStreamSubscribeService(resources, responseObserver -> {
            responseObserver.onNext(subscribeStreamResponse(blockItemSet(blockHead(0))));
            responseObserver.onError(new StatusException(Status.UNAVAILABLE));
        });

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasCauseInstanceOf(StatusException.class);
        assertThat(node.isActive()).isTrue();
    }

    @Test
    void streamRecordFileItemThenBlockItems(Resources resources) {
        // given
        var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(1), recordFileItem(), blockProof())),
                subscribeStreamResponse(1),
                subscribeStreamResponse(blockItemSet(blockHead(2), eventHeader(), blockProof())),
                subscribeStreamResponse(2),
                subscribeStreamResponse(SubscribeStreamResponse.Code.SUCCESS));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        var streamed = new ArrayList<BlockStream>();
        node.streamBlocks(1, null, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed)
                .hasSize(2)
                .satisfies(
                        blocks -> assertRecordItem(blocks.getFirst(), 1),
                        blocks -> assertBlockStream(blocks.getLast(), 2));
    }

    @Test
    void streamTimeout(Resources resources) {
        // given
        var latch = new CountDownLatch(1);
        runBlockStreamSubscribeService(resources, responseObserver -> {
            try {
                latch.await();
                responseObserver.onNext(subscribeStreamResponse(SubscribeStreamResponse.Code.SUCCESS));
                responseObserver.onCompleted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, Duration.ofMillis(100)))
                .isInstanceOf(BlockStreamException.class)
                .hasCauseInstanceOf(TimeoutException.class);
        assertThat(node.isActive()).isTrue();
        assertCloseReason("timeout");
        latch.countDown();
    }

    @Test
    void streamResponseExceedsMaxStreamResponseSize() {
        // given a malicious block node which replies with a zstd bomb of 32 GB once decompressed. gRPC enforces the max
        // inbound message size against both the compressed and the decompressed bytes, so the response is rejected
        // mid-decompression, long before 32GB is materialized.
        final var maxStreamResponseSize = DataSize.ofMegabytes(1);
        streamProperties.setMaxStreamResponseSize(maxStreamResponseSize);
        blockNodeSimulator = new BlockNodeSimulator()
                .withBlocks(new BlockGenerator(0).next(1))
                .withHttpChannel()
                .withZstdBomb(DataSize.ofGigabytes(32))
                .start();
        node = httpBlockNode(blockNodeSimulator);

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
    }

    @Test
    void streamTooManyBlockItems(Resources resources) {
        // given
        streamProperties.setMaxBlockItems(2);
        var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(1), eventHeader())),
                subscribeStreamResponse(blockItemSet(eventHeader(), blockProof())));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(1, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessage("Too many block items in a pending block: received 4, limit 2");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void streamBlockExceedsMaxBlockSize(final boolean compressed) {
        // Given a 64KB all-zero highly compressible payload, regardless of the compression, the size limit is over the
        // uncompressed data, so it should hit the limit.
        streamProperties.setMaxBlockSize(DataSize.ofKilobytes(16));
        blockNodeSimulator = new BlockNodeSimulator()
                .withBlocks(compressibleBlock(64 * 1024))
                .withHttpChannel()
                .withZstdCompression(compressed)
                .start();
        node = httpBlockNode(blockNodeSimulator);

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                .isInstanceOf(BlockStreamException.class)
                .hasMessageContaining("Pending block too large");
    }

    @Test
    void streamWithUnknownField(Resources resources) {
        // given a block header with an unknown field ahead of its known fields, as if produced with a newer version of
        // the protobuf definitions
        final var blockHeader = withUnknownField(blockHead(1));
        final var blockItemSet = BlockItemSetUnparsed.newBuilder()
                .addBlockItems(blockHeader)
                .addBlockItems(toUnparsed(eventHeader()))
                .addBlockItems(toUnparsed(blockProof()))
                .build();
        runRawBlockStreamSubscribeService(
                resources,
                List.of(
                        SubscribeStreamResponseUnparsed.newBuilder()
                                .setBlockItems(blockItemSet)
                                .build()
                                .toByteArray(),
                        subscribeStreamResponse(1).toByteArray()));

        // when
        final var streamed = new ArrayList<BlockStream>();
        node.streamBlocks(1, null, accumulate(streamed), TIMEOUT);

        // then the block header is kept as received, which differs from the re-serialized parsed block header
        assertThat(streamed).singleElement().satisfies(blockStream -> {
            final byte[] actual = blockStream.blockItems().getFirst().toByteArray();
            final var parsed = BlockItem.parseFrom(actual);
            assertThat(parsed.getBlockHeader().getNumber()).isOne();
            assertThat(actual).isEqualTo(blockHeader.toByteArray()).isNotEqualTo(parsed.toByteArray());
        });
    }

    @Test
    void streamWithinMaxBlockSize() {
        // given
        blockNodeSimulator = new BlockNodeSimulator()
                .withBlocks(new BlockGenerator(0).next(1))
                .withHttpChannel()
                .start();
        node = httpBlockNode(blockNodeSimulator);
        final var streamed = new ArrayList<BlockStream>();

        // when
        node.streamBlocks(0, null, accumulate(streamed), TIMEOUT);

        // then
        assertThat(streamed)
                .hasSize(1)
                .first()
                .satisfies(
                        block -> assertBlockStream(block, 0),
                        block -> assertThat(block.size()).isPositive());
    }

    @Test
    void stringify() {
        var expected = String.format(
                "BlockNode(%s)", blockNodeProperties.getEndpoints().first());
        assertThat(node.toString()).isEqualTo(expected);
        assertThat(node.getSubscribeStreamName()).isEqualTo(expected);
    }

    @Test
    void subscribeStreamName() {
        // given
        final var statusEndpoint = singleServiceEndpoint(BlockNodeApi.STATUS, "host", 40840);
        final var subscribeStreamEndpoint = singleServiceEndpoint(BlockNodeApi.SUBSCRIBE_STREAM, "host", 40841);
        final var properties = new BlockNodeProperties();
        properties.setEndpoints(new TreeSet<>(List.of(statusEndpoint, subscribeStreamEndpoint)));
        final var blockNode = new BlockNode(
                InProcessManagedChannelBuilderProvider.INSTANCE,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                properties,
                streamProperties);

        // when, then
        assertThat(blockNode.toString()).isEqualTo("BlockNode(host:40840)");
        assertThat(blockNode.getSubscribeStreamName()).isEqualTo("BlockNode(host:40841)");
        blockNode.close();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            STATUS, SUBSCRIBE_STREAM
            SUBSCRIBE_STREAM, STATUS
            """)
    void throwsWhenMissingApi(final BlockNodeApi provided, final String missing) {
        final var endpoint = singleServiceEndpoint(provided, "a", 40840);
        final var properties = new BlockNodeProperties();
        properties.setEndpoints(ImmutableSortedSet.of(endpoint));
        assertThatCode(() -> new BlockNode(
                        InProcessManagedChannelBuilderProvider.INSTANCE,
                        NOOP_GRPC_BUFFER_DISPOSER,
                        meterRegistry,
                        properties,
                        streamProperties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Block node doesn't provide %s API".formatted(missing));
    }

    @Test
    void createsSingleChannel() {
        // given
        final var provider = Mockito.spy(InProcessManagedChannelBuilderProvider.INSTANCE);

        // when
        var blockNode = new BlockNode(
                provider, NOOP_GRPC_BUFFER_DISPOSER, meterRegistry, blockNodeProperties, streamProperties);

        // then
        Mockito.verify(provider, Mockito.times(1)).get(SERVER, 40840, false);
        blockNode.close();
    }

    @Test
    void tryReadmit(Resources resources) {
        // given
        assertThat(node.tryReadmit(false).isActive()).isTrue();
        runBlockStreamSubscribeService(
                resources,
                ResponsesOrError.fromResponse(subscribeStreamResponse(SubscribeStreamResponse.Code.NOT_AVAILABLE)));

        // when
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                    .isInstanceOf(BlockStreamException.class)
                    .hasMessageContaining("Received status NOT_AVAILABLE from " + node);
        }

        // then
        assertThat(node.tryReadmit(false).isActive()).isFalse();
        assertThat(node.tryReadmit(true).isActive()).isTrue();

        // when become inactive again
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT))
                    .isInstanceOf(BlockStreamException.class)
                    .hasMessageContaining("Received status NOT_AVAILABLE from " + node);
        }

        // and readmit delay elapsed
        var future = Instant.now().plus(streamProperties.getReadmitDelay()).plusSeconds(1);
        try (var mockedInstant = Mockito.mockStatic(Instant.class)) {
            mockedInstant.when(Instant::now).thenReturn(future);
            assertThat(node.isActive()).isFalse();
            assertThat(node.tryReadmit(false).isActive()).isTrue();
        }
    }

    @Test
    void streamBlocksSuccessDoesNotIncreaseErrorMetric(Resources resources) {
        // given
        var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0))),
                subscribeStreamResponse(blockItemSet()),
                subscribeStreamResponse(blockItemSet(eventHeader(), blockProof())),
                subscribeStreamResponse(0),
                subscribeStreamResponse(blockItemSet(blockHead(1), eventHeader(), blockProof())),
                subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        node.streamBlocks(0, null, IGNORE, TIMEOUT);

        // then
        assertThat(meterRegistry.find(ERROR_METRIC_NAME).counter().count()).isEqualTo(0);
    }

    @Test
    void streamBlocksIncrementErrorMetricOnException(Resources resources) {
        // given
        var responses = List.of(subscribeStreamResponse(blockItemSet(recordFileItem(), blockHead(0))));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when, then
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
        assertThatThrownBy(() -> node.streamBlocks(0, null, IGNORE, TIMEOUT)).isInstanceOf(BlockStreamException.class);
        assertThat(meterRegistry
                        .get(ERROR_METRIC_NAME)
                        .tag("block_node", getSubscribeStreamEndpoint())
                        .counter()
                        .count())
                .isEqualTo(2);
    }

    @Test
    void streamClosedCompleted(final Resources resources) {
        // given
        final var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0), eventHeader(), blockProof())),
                subscribeStreamResponse(0),
                subscribeStreamResponse(SubscribeStreamResponse.Code.SUCCESS));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        final var blockNodes = new ArrayList<String>();
        node.streamBlocks(
                0,
                null,
                (_, blockNode) -> {
                    blockNodes.add(blockNode);
                    return false;
                },
                TIMEOUT);

        // then
        assertThat(blockNodes).containsExactly(getSubscribeStreamEndpoint());
        assertCloseReason("completed");
    }

    @Test
    void streamClosedRescheduled(final Resources resources) {
        // given
        final var responses = List.of(
                subscribeStreamResponse(blockItemSet(blockHead(0), eventHeader(), blockProof())),
                subscribeStreamResponse(0),
                subscribeStreamResponse(blockItemSet(blockHead(1), eventHeader(), blockProof())),
                subscribeStreamResponse(1));
        runBlockStreamSubscribeService(resources, ResponsesOrError.fromResponses(responses));

        // when
        node.streamBlocks(0, null, (_, _) -> true, TIMEOUT);

        // then
        assertCloseReason("rescheduled");
    }

    /**
     * @param bounds Flattened inclusive range bounds, e.g. {@code serverStatusDetailResponse(0, 5, 10, 20)} for the
     *     ranges [0, 5] and [10, 20]
     */
    private static ServerStatusDetailResponse serverStatusDetailResponse(final long... bounds) {
        final var builder = ServerStatusDetailResponse.newBuilder();
        for (int i = 0; i < bounds.length; i += 2) {
            builder.addAvailableRanges(
                    BlockRange.newBuilder().setRangeStart(bounds[i]).setRangeEnd(bounds[i + 1]));
        }

        return builder.build();
    }

    private void assertCloseReason(final String reason) {
        assertThat(meterRegistry.find(CLOSE_METRIC_NAME).counters())
                .singleElement()
                .satisfies(counter -> {
                    assertThat(counter.getId().getTag("block_node")).isEqualTo(getSubscribeStreamEndpoint());
                    assertThat(counter.getId().getTag("reason")).isEqualTo(reason);
                    assertThat(counter.count()).isOne();
                });
    }

    private String getSubscribeStreamEndpoint() {
        return blockNodeProperties.getEndpoints().first().toString();
    }

    private BiFunction<BlockStream, String, Boolean> accumulate(Collection<BlockStream> collection) {
        return (blockStream, _) -> {
            collection.add(blockStream);
            return false;
        };
    }

    private void assertRecordItem(BlockStream blockStream, long number) {
        assertBlockStream(
                blockStream,
                number,
                blockItems -> assertThat(blockItems.get(1).getItemCase()).isEqualTo(BlockItem.ItemCase.RECORD_FILE));
    }

    private BlockNodeProperties blockNodeProperties(String host, int port, int priority) {
        final var properties = singleEndpointProperties(host, port);
        properties.setPriority(priority);
        return properties;
    }

    private void assertBlockStream(BlockStream blockStream, long number) {
        assertBlockStream(blockStream, number, _ -> {});
    }

    private void assertBlockStream(
            BlockStream blockStream, long number, ThrowingConsumer<List<BlockItem>> extraBlockItemAssert) {
        assertThat(blockStream)
                .satisfies(b -> assertThat(b.blockCompleteTime())
                        .isGreaterThan(Instant.now().minusSeconds(10).toEpochMilli()))
                .returns(BlockFile.getFilename(number, false), BlockStream::filename)
                .extracting(b -> toParsed(b.blockItems()))
                .satisfies(
                        x -> assertThat(x.getFirst())
                                .returns(BlockItem.ItemCase.BLOCK_HEADER, BlockItem::getItemCase)
                                .extracting(BlockItem::getBlockHeader)
                                .returns(number, BlockHeader::getNumber),
                        x -> assertThat(x.getLast()).returns(BlockItem.ItemCase.BLOCK_PROOF, BlockItem::getItemCase),
                        extraBlockItemAssert);
    }

    private List<BlockGenerator.BlockRecord> compressibleBlock(int payloadSize) {
        final var payload = BlockItem.newBuilder()
                .setSignedTransaction(ByteString.copyFrom(new byte[payloadSize]))
                .build();
        return List.of(new BlockGenerator.BlockRecord(blockItemSet(blockHead(0), payload, blockProof())));
    }

    private BlockNode httpBlockNode(final BlockNodeSimulator blockNodeSimulator) {
        final var provider = new ManagedChannelBuilderProviderImpl(meterRegistry, new ZstdCodec());
        return new BlockNode(
                provider,
                NOOP_GRPC_BUFFER_DISPOSER,
                meterRegistry,
                blockNodeSimulator.toClientProperties(),
                streamProperties);
    }

    private void runBlockNodeService(Resources resources, Supplier<ServerStatusDetailResponse> responseProvider) {
        var service = new BlockNodeServiceGrpc.BlockNodeServiceImplBase() {
            @Override
            public void serverStatusDetail(
                    final ServerStatusDetailRequest request,
                    final StreamObserver<ServerStatusDetailResponse> responseObserver) {
                responseObserver.onNext(responseProvider.get());
                responseObserver.onCompleted();
            }
        };
        startServer(resources, service);
    }

    private Server runBlockNodeService(final Resources resources, final List<Object> responseOrError) {
        final var iter = responseOrError.iterator();
        final var service = new BlockNodeServiceGrpc.BlockNodeServiceImplBase() {
            @Override
            public void serverStatusDetail(
                    final ServerStatusDetailRequest request,
                    final StreamObserver<ServerStatusDetailResponse> responseObserver) {
                if (iter.hasNext()) {
                    final var object = iter.next();
                    if (object instanceof ServerStatusDetailResponse response) {
                        responseObserver.onNext(response);
                        responseObserver.onCompleted();
                        return;
                    } else if (object instanceof Throwable error) {
                        responseObserver.onError(error);
                        return;
                    }
                }

                responseObserver.onError(new RuntimeException("Unknown"));
            }
        };
        return startServer(resources, service);
    }

    private Server runBlockStreamSubscribeService(
            Resources resources, Consumer<StreamObserver<SubscribeStreamResponse>> responseProvider) {
        var service = new BlockStreamSubscribeServiceGrpc.BlockStreamSubscribeServiceImplBase() {
            @Override
            public void subscribeBlockStream(
                    SubscribeStreamRequest request, StreamObserver<SubscribeStreamResponse> responseObserver) {
                responseProvider.accept(responseObserver);
            }
        };
        return startServer(resources, service);
    }

    private Server runBlockStreamSubscribeService(Resources resources, ResponsesOrError responsesOrError) {
        return runBlockStreamSubscribeService(resources, responseObserver -> {
            if (!responsesOrError.getResponses().isEmpty()) {
                responsesOrError.getResponses().forEach(responseObserver::onNext);
                responseObserver.onCompleted();
            } else {
                responseObserver.onError(responsesOrError.getError());
            }
        });
    }

    // Serves the response bytes as is, so they aren't re-serialized with the protobuf classes
    private Server runRawBlockStreamSubscribeService(final Resources resources, final List<byte[]> responses) {
        final var method = BlockStreamSubscribeServiceGrpc.getSubscribeBlockStreamMethod().toBuilder(
                        RAW_MARSHALLER, RAW_MARSHALLER)
                .build();
        final var service = ServerServiceDefinition.builder(BlockStreamSubscribeServiceGrpc.SERVICE_NAME)
                .addMethod(method, ServerCalls.asyncServerStreamingCall((_, responseObserver) -> {
                    responses.forEach(responseObserver::onNext);
                    responseObserver.onCompleted();
                }))
                .build();
        return startServer(resources, () -> service);
    }

    @SneakyThrows
    private Server startServer(Resources resources, BindableService service) {
        var server = InProcessServerBuilder.forName(SERVER)
                .addService(service)
                .build()
                .start();
        resources.register(server);
        return server;
    }

    @SneakyThrows
    private void stopServer(Server server) {
        server.shutdown();
        server.awaitTermination();
    }
}
