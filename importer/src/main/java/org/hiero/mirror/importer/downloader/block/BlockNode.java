// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block;

import static org.hiero.block.internal.protoc.BlockItemUnparsed.ItemCase.BLOCK_HEADER;
import static org.hiero.mirror.common.util.DomainUtils.parseProtobuf;
import static org.hiero.mirror.importer.downloader.block.scheduler.Scheduler.EARLIEST_AVAILABLE_BLOCK_NUMBER;

import com.google.common.base.Stopwatch;
import com.hedera.hapi.block.stream.output.protoc.BlockHeader;
import io.grpc.CallOptions;
import io.grpc.ClientStreamTracer;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.BlockingClientCall;
import io.grpc.stub.ClientCalls;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.hiero.block.api.protoc.BlockEnd;
import org.hiero.block.api.protoc.BlockNodeServiceGrpc;
import org.hiero.block.api.protoc.BlockRange;
import org.hiero.block.api.protoc.BlockStreamSubscribeServiceGrpc;
import org.hiero.block.api.protoc.ServerStatusDetailRequest;
import org.hiero.block.api.protoc.ServerStatusDetailResponse;
import org.hiero.block.api.protoc.SubscribeStreamRequest;
import org.hiero.block.api.protoc.SubscribeStreamResponse;
import org.hiero.block.internal.protoc.BlockItemSetUnparsed;
import org.hiero.block.internal.protoc.BlockItemUnparsed;
import org.hiero.block.internal.protoc.SubscribeStreamResponseUnparsed;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.domain.node.RegisteredServiceEndpoint.BlockNodeApi;
import org.hiero.mirror.common.domain.transaction.BlockFile;
import org.hiero.mirror.importer.downloader.block.scheduler.Latency;
import org.hiero.mirror.importer.downloader.block.scheduler.Scheduler;
import org.hiero.mirror.importer.exception.BlockStreamException;
import org.hiero.mirror.importer.reader.block.BlockStream;
import org.hiero.mirror.importer.util.Utility;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@CustomLog
@NullMarked
public final class BlockNode implements AutoCloseable, Comparable<BlockNode> {

    static final String CLOSE_METRIC_NAME = "hiero.mirror.importer.block.subscriber.close";
    static final String ERROR_METRIC_NAME = "hiero.mirror.importer.stream.error";
    static final String STREAM_DURATION_METRIC_NAME = "hiero.mirror.importer.block.stream.duration";

    private static final String BLOCK_NODE_TAG = "block_node";
    private static final String CLOSE_REASON_COMPLETED = "completed";
    private static final String CLOSE_REASON_RESCHEDULED = "rescheduled";
    private static final String REASON_TAG = "reason";

    private static final Comparator<BlockNode> COMPARATOR = Comparator.comparing(BlockNode::getProperties);
    private static final ServerStatusDetailRequest SERVER_STATUS_DETAIL_REQUEST = ServerStatusDetailRequest.newBuilder()
            .setExcludeStoredRanges(true)
            .setExcludeVersions(true)
            .build();
    // The generated subscribeBlockStream method, except that the response is parsed as SubscribeStreamResponseUnparsed
    // to keep the block items' serialized bytes as received
    private static final MethodDescriptor<SubscribeStreamRequest, SubscribeStreamResponseUnparsed>
            SUBSCRIBE_BLOCK_STREAM_METHOD = BlockStreamSubscribeServiceGrpc.getSubscribeBlockStreamMethod().toBuilder(
                            ProtoUtils.marshaller(SubscribeStreamRequest.getDefaultInstance()),
                            ProtoUtils.marshaller(SubscribeStreamResponseUnparsed.getDefaultInstance()))
                    .build();

    private final MeterProvider<Counter> closeMetric;
    private final AtomicInteger errors = new AtomicInteger();
    private final Counter errorsMetric;
    private final BiConsumer<String, BlockingClientCall<?, ?>> grpcBufferDisposer;
    private final String name;

    @Getter
    private final Latency latency = new Latency();

    @Getter
    private final String subscribeStreamEndpoint;

    @Getter
    private final String subscribeStreamName;

    @Getter
    private final BlockNodeProperties properties;

    private final AtomicReference<Instant> readmitTime = new AtomicReference<>(Instant.now());
    private final ManagedChannel statusChannel;
    private final MeterProvider<Timer> streamDurationMetric;
    private final StreamProperties streamProperties;
    private final ManagedChannel subscribeStreamChannel;

    @Getter
    private volatile boolean active = true;

    public BlockNode(
            final ManagedChannelBuilderProvider channelBuilderProvider,
            final BiConsumer<String, BlockingClientCall<?, ?>> grpcBufferDisposer,
            final MeterRegistry meterRegistry,
            final BlockNodeProperties properties,
            final StreamProperties streamProperties) {
        this.grpcBufferDisposer = grpcBufferDisposer;
        this.properties = properties;
        this.streamProperties = streamProperties;

        final var statusEndpoint = getEndpoint(BlockNodeApi.STATUS, properties.getEndpoints());
        final var subscribeStreamEndpoint = getEndpoint(BlockNodeApi.SUBSCRIBE_STREAM, properties.getEndpoints());
        statusChannel = buildChannel(channelBuilderProvider, statusEndpoint, streamProperties);

        if (subscribeStreamEndpoint == statusEndpoint) {
            subscribeStreamChannel = statusChannel;
        } else {
            subscribeStreamChannel = buildChannel(channelBuilderProvider, subscribeStreamEndpoint, streamProperties);
        }

        this.subscribeStreamEndpoint = subscribeStreamEndpoint.toString();
        closeMetric = Counter.builder(CLOSE_METRIC_NAME)
                .description("The number of block stream subscriptions that ended")
                .tag(BLOCK_NODE_TAG, this.subscribeStreamEndpoint)
                .withRegistry(meterRegistry);
        errorsMetric = Counter.builder(ERROR_METRIC_NAME)
                .description("The number of errors that occurred while communicating with a particular block node.")
                .tag("type", StreamType.BLOCK.toString())
                .tag(BLOCK_NODE_TAG, this.subscribeStreamEndpoint)
                .register(meterRegistry);
        name = String.format("BlockNode(%s)", statusEndpoint);
        streamDurationMetric = Timer.builder(STREAM_DURATION_METRIC_NAME)
                .description("The time it took to stream a complete block from a block node")
                .withRegistry(meterRegistry);
        subscribeStreamName = String.format("BlockNode(%s)", subscribeStreamEndpoint);
    }

    @Override
    public void close() {
        shutdownChannel(statusChannel);

        if (subscribeStreamChannel != statusChannel) {
            shutdownChannel(subscribeStreamChannel);
        }
    }

    /**
     * Checks the block node's available block ranges for the requested block.
     *
     * @param blockNumber The block number to look for, or {@link Scheduler#EARLIEST_AVAILABLE_BLOCK_NUMBER} to ask for
     *                    the node's earliest available block
     * @return The block number the node can serve, or null when it can't serve the request
     */
    public @Nullable Long getBlockOrEarliest(final long blockNumber) {
        try {
            final var response = getServerStatusDetail();
            if (blockNumber == EARLIEST_AVAILABLE_BLOCK_NUMBER) {
                return findEarliest(response);
            }

            return hasBlock(response, blockNumber) ? blockNumber : null;
        } catch (final Exception ex) {
            log.warn("Failed to get server status detail for {}: {}", this, ex.getMessage());
            onError(BlockNodeStatus.of(ex));
            return null;
        }
    }

    /**
     * Checks whether the block node has the block. A failed call doesn't count toward deactivating the node.
     */
    public boolean hasBlock(final long blockNumber) {
        return hasBlock(getServerStatusDetail(), blockNumber);
    }

    /**
     * Streams a single block to measure latency. A failure doesn't count toward deactivating the node.
     */
    public void probeBlock(
            final long blockNumber,
            final BiFunction<BlockStream, String, Boolean> onBlockStream,
            final Duration timeout) {
        stream(blockNumber, blockNumber, onBlockStream, timeout, false);
    }

    public void streamBlocks(
            final long blockNumber,
            @Nullable final Long endBlockNumber,
            final BiFunction<BlockStream, String, Boolean> onBlockStream,
            final Duration timeout) {
        stream(blockNumber, endBlockNumber, onBlockStream, timeout, true);
    }

    @Override
    public int compareTo(final BlockNode other) {
        return COMPARATOR.compare(this, other);
    }

    @Override
    public String toString() {
        return name;
    }

    public BlockNode tryReadmit(final boolean force) {
        if (!active && (force || Instant.now().isAfter(readmitTime.get()))) {
            active = true;
        }

        return this;
    }

    private static ManagedChannel buildChannel(
            final ManagedChannelBuilderProvider channelBuilderProvider,
            final BlockNodeProperties.ServiceEndpoint serviceEndpoint,
            final StreamProperties streamProperties) {
        final int maxInboundMessageSize =
                (int) streamProperties.getMaxStreamResponseSize().toBytes();
        return channelBuilderProvider
                .get(serviceEndpoint.getHost(), serviceEndpoint.getPort(), serviceEndpoint.isRequiresTls())
                .keepAliveTime(streamProperties.getKeepAliveTime().toMillis(), TimeUnit.MILLISECONDS)
                .keepAliveTimeout(streamProperties.getKeepAliveTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .keepAliveWithoutCalls(streamProperties.isKeepAliveWithoutCalls())
                .maxInboundMessageSize(maxInboundMessageSize)
                .build();
    }

    private static @Nullable Long findEarliest(final ServerStatusDetailResponse response) {
        Long earliest = null;
        for (final var range : response.getAvailableRangesList()) {
            if (isValid(range)) {
                earliest = earliest == null ? range.getRangeStart() : Math.min(earliest, range.getRangeStart());
            }
        }

        return earliest;
    }

    private static @Nullable String getCloseReason(final BlockNodeStatus status) {
        return status != BlockNodeStatus.IGNORED ? status.name().toLowerCase(Locale.ROOT) : null;
    }

    private static BlockNodeProperties.ServiceEndpoint getEndpoint(
            final BlockNodeApi api, final Collection<BlockNodeProperties.ServiceEndpoint> endpoints) {
        for (final var endpoint : endpoints) {
            if (endpoint.getApis().contains(api)) {
                return endpoint;
            }
        }

        throw new IllegalStateException("Block node doesn't provide %s API".formatted(api));
    }

    private static boolean hasBlock(final ServerStatusDetailResponse response, final long blockNumber) {
        for (final var range : response.getAvailableRangesList()) {
            if (isValid(range) && blockNumber >= range.getRangeStart() && blockNumber <= range.getRangeEnd()) {
                return true;
            }
        }

        return false;
    }

    private static boolean isValid(final BlockRange range) {
        return range.getRangeStart() >= 0 && range.getRangeEnd() >= range.getRangeStart();
    }

    private ServerStatusDetailResponse getServerStatusDetail() {
        return BlockNodeServiceGrpc.newBlockingStub(statusChannel)
                .withDeadlineAfter(streamProperties.getResponseTimeout())
                .serverStatusDetail(SERVER_STATUS_DETAIL_REQUEST);
    }

    /**
     * Counts an error, and deactivates the node until the readmit time when the failure is deactivating or the
     * consecutive errors reach maxSubscribeAttempts. An inactive node keeps its readmit time.
     */
    private void onError(final BlockNodeStatus failure) {
        if (failure == BlockNodeStatus.IGNORED) {
            return;
        }

        errorsMetric.increment();

        if (!active) {
            // Don't further push the readmit time if it's already inactive
            return;
        }

        if ((!failure.isDeactivating() && errors.incrementAndGet() < streamProperties.getMaxAttempts())) {
            return;
        }

        active = false;
        errors.set(0);
        readmitTime.set(Instant.now().plus(streamProperties.getReadmitDelay()));
        if (failure.isDeactivating()) {
            log.warn("Marking connection to {} as inactive since the call is {}", this, failure);
        } else {
            log.warn("Marking connection to {} as inactive after {} attempts", this, streamProperties.getMaxAttempts());
        }
    }

    private void shutdownChannel(final ManagedChannel channel) {
        if (channel.isShutdown()) {
            return;
        }

        channel.shutdown();
        try {
            if (!channel.awaitTermination(streamProperties.getShutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                channel.shutdownNow();
            }
        } catch (final InterruptedException _) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void stream(
            final long blockNumber,
            @Nullable final Long endBlockNumber,
            final BiFunction<BlockStream, String, Boolean> onBlockStream,
            final Duration timeout,
            final boolean trackErrors) {
        BlockingClientCall<SubscribeStreamRequest, SubscribeStreamResponseUnparsed> grpcCall = null;
        @Nullable String closeReason = null;
        boolean responded = false;

        try {
            final long effectiveEndBlockNumber = endBlockNumber == null ? -1L : endBlockNumber;
            final var uncompressedBytes = new AtomicLong();
            final var assembler = new BlockAssembler(
                    onBlockStream, effectiveEndBlockNumber, trackErrors, blockNumber, timeout, uncompressedBytes);
            final var request = SubscribeStreamRequest.newBuilder()
                    .setEndBlockNumber(effectiveEndBlockNumber)
                    .setStartBlockNumber(blockNumber)
                    .build();
            grpcCall = ClientCalls.blockingV2ServerStreamingCall(
                    subscribeStreamChannel,
                    SUBSCRIBE_BLOCK_STREAM_METHOD,
                    CallOptions.DEFAULT.withStreamTracerFactory(new UncompressedSizeTracerFactory(uncompressedBytes)),
                    request);
            SubscribeStreamResponseUnparsed response;

            boolean running = true;
            while (running && (response = grpcCall.read(assembler.timeout(), TimeUnit.MILLISECONDS)) != null) {
                responded = true;
                switch (response.getResponseCase()) {
                    case BLOCK_ITEMS -> assembler.onBlockItemSet(response.getBlockItems());
                    case END_OF_BLOCK -> {
                        running = !assembler.onEndOfBlock(response.getEndOfBlock());
                        if (!running) {
                            log.debug("Cancelling the subscription");
                        }
                    }
                    case STATUS -> {
                        final var status = response.getStatus();
                        if (status == SubscribeStreamResponse.Code.SUCCESS) {
                            // The server may end the stream gracefully for various reasons, and this shouldn't be
                            // treated as an error.
                            log.info("{} ended the subscription with {}", subscribeStreamName, status);
                            running = false;
                            break;
                        }

                        throw new BlockStreamException(
                                "Received status " + response.getStatus() + " from " + subscribeStreamName);
                    }
                    default ->
                        throw new BlockStreamException(
                                "Unknown response case " + response.getResponseCase() + " from " + subscribeStreamName);
                }
            }

            closeReason = assembler.isRescheduled() ? CLOSE_REASON_RESCHEDULED : CLOSE_REASON_COMPLETED;
            if (trackErrors) {
                // Only clear errors when the subscription ends gracefully
                errors.set(0);
            }
        } catch (final BlockStreamException ex) {
            if (trackErrors) {
                onError(BlockNodeStatus.ERROR);
                closeReason = getCloseReason(BlockNodeStatus.ERROR);
            }

            throw ex;
        } catch (final Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            if (trackErrors) {
                final var failure = BlockNodeStatus.of(ex);
                // A node that drops the connection mid-stream was reachable, e.g. it may be restarting
                final var status =
                        responded && failure == BlockNodeStatus.UNREACHABLE ? BlockNodeStatus.ERROR : failure;
                onError(status);
                closeReason = getCloseReason(status);
            }

            throw new BlockStreamException(ex);
        } finally {
            if (trackErrors && closeReason != null) {
                closeMetric.withTag(REASON_TAG, closeReason).increment();
            }

            if (grpcCall != null) {
                grpcCall.cancel("unsubscribe", null);
                grpcBufferDisposer.accept(subscribeStreamName, grpcCall);
            }
        }
    }

    /**
     * A stream tracer factory that accumulates the decompressed size of inbound messages.
     */
    @RequiredArgsConstructor
    private static final class UncompressedSizeTracerFactory extends ClientStreamTracer.Factory {

        private final AtomicLong uncompressedBytes;

        @Override
        public ClientStreamTracer newClientStreamTracer(
                final ClientStreamTracer.StreamInfo info, final Metadata headers) {
            return new ClientStreamTracer() {
                @Override
                public void inboundUncompressedSize(final long bytes) {
                    uncompressedBytes.addAndGet(bytes);
                }
            };
        }
    }

    private final class BlockAssembler {

        private final BiFunction<BlockStream, String, Boolean> blockStreamConsumer;
        private final long endBlockNumber;
        private final List<List<BlockItemUnparsed>> pending = new ArrayList<>();
        private final boolean recordStreamDuration;
        private final long startBlockNumber;
        private final Stopwatch stopwatch;
        private final Duration timeout;
        private final AtomicLong uncompressedBytes;

        private long blockStartBytes = 0;
        private long blockStartTime;
        private int completedBlocks = 0;
        private @Nullable BlockHeader currentBlockHeader;
        private int pendingCount = 0;

        @Getter
        private boolean rescheduled;

        BlockAssembler(
                final BiFunction<BlockStream, String, Boolean> blockStreamConsumer,
                final long endBlockNumber,
                final boolean recordStreamDuration,
                final long startBlockNumber,
                final Duration timeout,
                final AtomicLong uncompressedBytes) {
            this.blockStreamConsumer = blockStreamConsumer;
            this.endBlockNumber = endBlockNumber;
            this.recordStreamDuration = recordStreamDuration;
            this.startBlockNumber = startBlockNumber;
            this.stopwatch = Stopwatch.createUnstarted();
            this.timeout = timeout;
            this.uncompressedBytes = uncompressedBytes;
        }

        void onBlockItemSet(final BlockItemSetUnparsed blockItemSet) {
            final var blockItems = blockItemSet.getBlockItemsList();
            if (blockItems.isEmpty()) {
                log.warn("Received empty BlockItemSet from block node");
                return;
            }

            final var firstItemCase = blockItems.getFirst().getItemCase();
            append(blockItems, firstItemCase);
        }

        Boolean onEndOfBlock(final BlockEnd blockEnd) {
            // reset block size bookkeeping whenever a block ends
            final int blockSize = (int) getBlockSize();
            blockStartBytes = uncompressedBytes.get();

            if (currentBlockHeader == null || pending.isEmpty()) {
                Utility.handleRecoverableError(
                        "Received end-of-block message for block {} while there's no pending block items",
                        blockEnd.getBlockNumber());
                return false;
            }

            final long blockNumber = currentBlockHeader.getNumber();
            if (blockNumber != blockEnd.getBlockNumber()) {
                Utility.handleRecoverableError(
                        "Block number mismatch in BlockHeader({}) and EndOfBlock({})",
                        blockNumber,
                        blockEnd.getBlockNumber());
            }

            final long blockCompleteTime = System.currentTimeMillis();
            if (recordStreamDuration) {
                streamDurationMetric
                        .withTag(BLOCK_NODE_TAG, subscribeStreamEndpoint)
                        .record(blockCompleteTime - blockStartTime, TimeUnit.MILLISECONDS);
            }

            final List<BlockItemUnparsed> block;
            if (pending.size() == 1) {
                block = pending.getFirst();
            } else {
                // assemble when there are more than one BlockItemSet
                block = new ArrayList<>();
                for (final var items : pending) {
                    block.addAll(items);
                }
            }

            completedBlocks++;
            currentBlockHeader = null;
            pending.clear();
            pendingCount = 0;
            stopwatch.reset();

            final var filename = BlockFile.getFilename(blockNumber, false);
            final var blockStream = new BlockStream(block, blockCompleteTime, null, filename, blockSize);
            log.info("Streamed block {} from {}", blockNumber, subscribeStreamName);

            // when either condition becomes true, inform the caller to stop sending items for assembling
            rescheduled = blockStreamConsumer.apply(blockStream, subscribeStreamEndpoint);
            return rescheduled || blockNumber == endBlockNumber;
        }

        long timeout() {
            if (!stopwatch.isRunning()) {
                stopwatch.start();
                return timeout.toMillis();
            }

            return timeout.toMillis() - stopwatch.elapsed(TimeUnit.MILLISECONDS);
        }

        private void append(final List<BlockItemUnparsed> blockItems, final BlockItemUnparsed.ItemCase firstItemCase) {
            if (firstItemCase == BLOCK_HEADER && !pending.isEmpty()) {
                throw new BlockStreamException(
                        "Received block items of a new block while the previous block is still pending");
            } else if (firstItemCase != BLOCK_HEADER && pending.isEmpty()) {
                throw new BlockStreamException("Incorrect first block item case " + firstItemCase);
            }

            pending.add(blockItems);
            pendingCount += blockItems.size();
            if (pendingCount > streamProperties.getMaxBlockItems()) {
                throw new BlockStreamException(String.format(
                        "Too many block items in a pending block: received %d, limit %d",
                        pendingCount, streamProperties.getMaxBlockItems()));
            }

            final long blockSize = getBlockSize();
            final long maxBlockSize = streamProperties.getMaxBlockSize().toBytes();
            if (blockSize > maxBlockSize) {
                throw new BlockStreamException(
                        String.format("Pending block too large: received %d bytes, limit %d", blockSize, maxBlockSize));
            }

            if (firstItemCase == BLOCK_HEADER) {
                blockStartTime = System.currentTimeMillis();
                currentBlockHeader = parseProtobuf(blockItems.getFirst().getBlockHeader(), BlockHeader::parseFrom);
                if (completedBlocks == 0 && startBlockNumber != currentBlockHeader.getNumber()) {
                    // Validate only the first block's number in this session; subsequent blocks are validated by
                    // sequential contiguity.
                    throw new BlockStreamException(String.format(
                            "First block has incorrect block number: received %d, expected %d",
                            currentBlockHeader.getNumber(), startBlockNumber));
                }
            }
        }

        private long getBlockSize() {
            // Note the size includes the extra bytes from the BlockItemSet message
            return uncompressedBytes.get() - blockStartBytes;
        }
    }
}
