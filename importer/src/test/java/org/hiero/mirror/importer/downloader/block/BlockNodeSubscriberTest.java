// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.importer.downloader.block.scheduler.Scheduler.EARLIEST_AVAILABLE_BLOCK_NUMBER;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mock.Strictness.LENIENT;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.asarkar.grpc.test.GrpcCleanupExtension;
import com.asarkar.grpc.test.Resources;
import io.grpc.Server;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.SneakyThrows;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.hiero.block.api.protoc.BlockNodeServiceGrpc;
import org.hiero.block.api.protoc.BlockRange;
import org.hiero.block.api.protoc.BlockStreamSubscribeServiceGrpc;
import org.hiero.block.api.protoc.ServerStatusDetailRequest;
import org.hiero.block.api.protoc.ServerStatusDetailResponse;
import org.hiero.block.api.protoc.SubscribeStreamRequest;
import org.hiero.block.api.protoc.SubscribeStreamResponse;
import org.hiero.block.api.protoc.SubscribeStreamResponse.Code;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.transaction.BlockFile;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.downloader.CommonDownloaderProperties;
import org.hiero.mirror.importer.downloader.block.cutover.CutoverService;
import org.hiero.mirror.importer.downloader.block.scheduler.LatencyService;
import org.hiero.mirror.importer.downloader.block.scheduler.SchedulerProperties;
import org.hiero.mirror.importer.downloader.block.scheduler.SchedulerSupplier;
import org.hiero.mirror.importer.downloader.block.scheduler.SchedulerType;
import org.hiero.mirror.importer.exception.BlockStreamException;
import org.hiero.mirror.importer.exception.NoBlockNodeAvailableException;
import org.hiero.mirror.importer.reader.block.BlockStream;
import org.hiero.mirror.importer.reader.block.BlockStreamReader;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith({GrpcCleanupExtension.class, MockitoExtension.class})
final class BlockNodeSubscriberTest extends BlockNodeTestBase {

    private final String[] SERVER_NAMES = {"test1", "test2", "test3"};

    private final DomainBuilder domainBuilder = new DomainBuilder();

    @Mock(strictness = LENIENT)
    private BlockNodeDiscoveryService blockNodeDiscoveryService;

    @Mock
    private BlockStreamReader blockStreamReader;

    @Mock
    private BlockStreamVerifier blockStreamVerifier;

    @AutoClose
    private BlockNodeSubscriber blockNodeSubscriber;

    @Mock
    private CutoverService cutoverService;

    private CommonDownloaderProperties commonDownloaderProperties;
    private Map<String, Server> servers;
    private Map<String, Integer> statusCalls;
    private Map<String, Integer> streamCalls;

    @BeforeEach
    void setup() {
        commonDownloaderProperties = new CommonDownloaderProperties(new ImporterProperties());
        final var blockProperties = new BlockProperties(commonDownloaderProperties.getImporterProperties());
        servers = new HashMap<>();
        statusCalls = new HashMap<>();
        streamCalls = new HashMap<>();
        final var blockNodeProperties = List.of(
                blockNodeProperties(0, SERVER_NAMES[0]),
                blockNodeProperties(0, SERVER_NAMES[1]),
                blockNodeProperties(1, SERVER_NAMES[2]));
        doReturn(blockNodeProperties).when(blockNodeDiscoveryService).getBlockNodes();
        final var schedulerProperties = new SchedulerProperties();
        schedulerProperties.setType(SchedulerType.PRIORITY);
        var schedulerFactory = new SchedulerSupplier(
                blockNodeDiscoveryService,
                blockProperties,
                mock(LatencyService.class),
                InProcessManagedChannelBuilderProvider.INSTANCE,
                meterRegistry,
                schedulerProperties);
        blockNodeSubscriber = new BlockNodeSubscriber(
                blockStreamReader,
                blockStreamVerifier,
                commonDownloaderProperties,
                cutoverService,
                blockProperties,
                schedulerFactory);
    }

    @ParameterizedTest(name = "last block number {0}")
    @CsvSource(textBlock = """
                            5, '1,0,0', '1,0,0'
                            6, '1,1,0', '0,1,0'
                            7, '1,1,1', '0,0,1'
                            """)
    void get(long lastBlockNumber, String expectedStatusCalls, String expectedStreamCalls, Resources resources) {
        // given
        doReturn(blockFile(0)).when(blockStreamReader).read(any());
        doReturn(lastBlockNumber + 1).when(cutoverService).getNextBlockNumber();
        doNothing().when(blockStreamVerifier).verify(any());
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(6, 6),
                ResponsesOrError.fromResponses(fullBlockResponses(6)));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(7, 7),
                ResponsesOrError.fromResponses(fullBlockResponses(7)));
        startServer(
                SERVER_NAMES[2],
                resources,
                serverStatusResponse(8, 8),
                ResponsesOrError.fromResponses(fullBlockResponses(8)));

        // when
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, expectedStatusCalls);
        assertCalls(streamCalls, expectedStreamCalls);
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, lastBlockNumber + 1);
            return true;
        }));
        verify(blockStreamVerifier).verify(any());
        verify(cutoverService).getNextBlockNumber();
    }

    @Test
    void getFromEarliestAvailableBlockNumber(Resources resources) {
        // given
        doReturn(new BlockFile()).when(blockStreamReader).read(any());
        doReturn(EARLIEST_AVAILABLE_BLOCK_NUMBER).when(cutoverService).getNextBlockNumber();
        doNothing().when(blockStreamVerifier).verify(any());
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(6, 6),
                ResponsesOrError.fromResponses(fullBlockResponses(6)));

        // when
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "1,0,0");
        assertCalls(streamCalls, "1,0,0");
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, 6);
            return true;
        }));
        verify(blockStreamVerifier).verify(any());
        verify(cutoverService).getNextBlockNumber();
    }

    @Test
    void getFromEarliestAvailableBlockNumberPastEndBlockNumber(Resources resources) {
        // given
        final var importerProperties = commonDownloaderProperties.getImporterProperties();
        importerProperties.setStartBlockNumber(EARLIEST_AVAILABLE_BLOCK_NUMBER);
        importerProperties.setEndBlockNumber(5L);
        doReturn(EARLIEST_AVAILABLE_BLOCK_NUMBER).when(cutoverService).getNextBlockNumber();
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(6, 6),
                ResponsesOrError.fromResponses(fullBlockResponses(6)));

        // when
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "1,0,0");
        assertCalls(streamCalls, "0,0,0");
        verify(blockStreamReader, never()).read(any());
        verify(blockStreamVerifier, never()).verify(any());
        verify(cutoverService).getNextBlockNumber();
    }

    @Test
    void getWhenBlockNotAvailable(Resources resources) {
        // given
        doReturn(21L).when(cutoverService).getNextBlockNumber();
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(6, 6),
                ResponsesOrError.fromResponses(fullBlockResponses(6)));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(7, 7),
                ResponsesOrError.fromResponses(fullBlockResponses(7)));
        startServer(
                SERVER_NAMES[2],
                resources,
                serverStatusResponse(8, 8),
                ResponsesOrError.fromResponses(fullBlockResponses(8)));

        // when
        assertThatThrownBy(blockNodeSubscriber::get)
                .isInstanceOf(NoBlockNodeAvailableException.class)
                .hasMessage("No block node can provide block 21");

        // then
        assertCalls(statusCalls, "1,1,1");
        assertCalls(streamCalls, "0,0,0");
        verifyNoInteractions(blockStreamReader);
        verify(blockStreamVerifier, never()).verify(any());
        verify(cutoverService).getNextBlockNumber();
    }

    @Test
    void getWhenEndBlockNumber(Resources resources) {
        // given
        commonDownloaderProperties.getImporterProperties().setEndBlockNumber(6L);
        doReturn(blockFile(0)).when(blockStreamReader).read(any());
        doReturn(6L, 7L).when(cutoverService).getNextBlockNumber();
        doNothing().when(blockStreamVerifier).verify(any());
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(1, 100),
                ResponsesOrError.fromResponses(fullBlockResponses(6))
                        .addResponse(subscribeStreamResponse(Code.SUCCESS)));

        // when
        blockNodeSubscriber.get(); // First call ends the stream
        blockNodeSubscriber.get(); // Second call never starts the stream

        // then
        assertCalls(statusCalls, "1,0,0");
        assertCalls(streamCalls, "1,0,0");
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, 6L);
            return true;
        }));
        verifyNoMoreInteractions(blockStreamReader);
        verify(blockStreamVerifier).verify(any());
        verifyNoMoreInteractions(blockStreamVerifier);
        verify(cutoverService, times(2)).getNextBlockNumber();
    }

    @Test
    void getWhenFirstNodeFails(Resources resources) {
        // given
        doReturn(10L).when(cutoverService).getNextBlockNumber();
        doReturn(blockFile(0)).when(blockStreamReader).read(any());
        doNothing().when(blockStreamVerifier).verify(any());
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(10, 10),
                ResponsesOrError.fromError(new RuntimeException("oops")));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(10, 11),
                ResponsesOrError.fromResponses(fullBlockResponses(10)).addResponses(fullBlockResponses(11)));
        startServer(
                SERVER_NAMES[2],
                resources,
                serverStatusResponse(10, 10),
                ResponsesOrError.fromResponses(fullBlockResponses(10)));

        // when, then
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(blockNodeSubscriber::get).isInstanceOf(BlockStreamException.class);
        }

        assertCalls(statusCalls, "3,0,0");
        assertCalls(streamCalls, "3,0,0");
        verifyNoInteractions(blockStreamReader);
        verify(blockStreamVerifier, never()).verify(any());
        verify(cutoverService, times(3)).getNextBlockNumber();

        // when get again from the second node
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "3,1,0");
        assertCalls(streamCalls, "3,1,0");
        verify(blockStreamVerifier, times(2)).verify(any());
        verify(cutoverService, times(4)).getNextBlockNumber();

        var captor = ArgumentCaptor.forClass(BlockStream.class);
        verify(blockStreamReader, times(2)).read(captor.capture());
        var values = captor.getAllValues();
        assertBlockStream(values.getFirst(), 10);
        assertBlockStream(values.get(1), 11);
    }

    @Test
    void getWhenAllFailThenForceReadmit(Resources resources) {
        // given
        doReturn(10L).when(cutoverService).getNextBlockNumber();
        doReturn(blockFile(10)).when(blockStreamReader).read(any());
        doNothing().when(blockStreamVerifier).verify(any());
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(10, 10),
                ResponsesOrError.fromError(new RuntimeException("oops")));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(10, 11),
                ResponsesOrError.fromError(new RuntimeException("oops")));

        // when, then
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(blockNodeSubscriber::get).isInstanceOf(BlockStreamException.class);
        }

        assertCalls(statusCalls, "3,3,0");
        assertCalls(streamCalls, "3,3,0");
        verifyNoInteractions(blockStreamReader);
        verify(blockStreamVerifier, never()).verify(any());
        verify(cutoverService, times(6)).getNextBlockNumber();

        // when servers become healthy however test1 no longer has the next block
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(20, 20),
                ResponsesOrError.fromResponses(fullBlockResponses(20)));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(10, 11),
                ResponsesOrError.fromResponses(fullBlockResponses(10)).addResponses(fullBlockResponses(11)));
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "4,4,0");
        assertCalls(streamCalls, "3,4,0");
        verify(blockStreamVerifier, times(2)).verify(any());
        verify(cutoverService, times(7)).getNextBlockNumber();

        var captor = ArgumentCaptor.forClass(BlockStream.class);
        verify(blockStreamReader, times(2)).read(captor.capture());
        var values = captor.getAllValues();
        assertBlockStream(values.getFirst(), 10);
        assertBlockStream(values.get(1), 11);
    }

    @Test
    void getWhenDiscoveredBlockNodesChange(Resources resources) {
        // given
        doReturn(blockFile(0)).when(blockStreamReader).read(any());
        doReturn(List.of(blockNodeProperties(0, SERVER_NAMES[0])))
                .when(blockNodeDiscoveryService)
                .getBlockNodes();
        doNothing().when(blockStreamVerifier).verify(any());
        doReturn(6L).when(cutoverService).getNextBlockNumber();
        startServer(
                SERVER_NAMES[0],
                resources,
                serverStatusResponse(6, 6),
                ResponsesOrError.fromResponses(fullBlockResponses(6)));
        startServer(
                SERVER_NAMES[1],
                resources,
                serverStatusResponse(7, 7),
                ResponsesOrError.fromResponses(fullBlockResponses(7)));
        startServer(
                SERVER_NAMES[2],
                resources,
                serverStatusResponse(8, 8),
                ResponsesOrError.fromResponses(fullBlockResponses(8)));

        // when
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "1,0,0");
        assertCalls(streamCalls, "1,0,0");
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, 6);
            return true;
        }));
        verify(blockNodeDiscoveryService).getBlockNodes();
        verify(blockStreamVerifier).verify(any());
        verify(cutoverService).getNextBlockNumber();

        // when
        clearInvocations(blockStreamReader);
        doReturn(List.of(blockNodeProperties(0, SERVER_NAMES[1]), blockNodeProperties(1, SERVER_NAMES[2])))
                .when(blockNodeDiscoveryService)
                .getBlockNodes();
        doReturn(7L).when(cutoverService).getNextBlockNumber();
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "1,1,0");
        assertCalls(streamCalls, "1,1,0");
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, 7);
            return true;
        }));
        verify(blockNodeDiscoveryService, times(2)).getBlockNodes();
        verify(blockStreamVerifier, times(2)).verify(any());
        verify(cutoverService, times(2)).getNextBlockNumber();

        // when
        clearInvocations(blockStreamReader);
        doReturn(8L).when(cutoverService).getNextBlockNumber();
        blockNodeSubscriber.get();

        // then
        assertCalls(statusCalls, "1,2,1");
        assertCalls(streamCalls, "1,1,1");
        verify(blockStreamReader).read(argThat(blockStream -> {
            assertBlockStream(blockStream, 8);
            return true;
        }));
        verify(blockNodeDiscoveryService, times(3)).getBlockNodes();
        verify(blockStreamVerifier, times(3)).verify(any());
        verify(cutoverService, times(3)).getNextBlockNumber();
    }

    private void assertBlockStream(BlockStream actual, long blockNumber) {
        assertThat(actual)
                .returns(null, BlockStream::bytes)
                .returns(BlockFile.getFilename(blockNumber, false), BlockStream::filename)
                .extracting(BlockStream::blockCompleteTime, InstanceOfAssertFactories.LONG)
                .isGreaterThan(0L);
    }

    private void assertCalls(Map<String, Integer> calls, String expected) {
        var actual = Arrays.stream(SERVER_NAMES)
                .map(name -> calls.getOrDefault(name, 0))
                .map(Object::toString)
                .collect(Collectors.joining(","));
        assertThat(actual).isEqualTo(expected);
    }

    private BlockNodeProperties blockNodeProperties(int priority, String serverName) {
        var properties = BlockNodeTestUtils.singleEndpointProperties(serverName);
        properties.setPriority(priority);
        return properties;
    }

    private BlockFile blockFile(long blockNumber) {
        long consensusTimestamp = domainBuilder.timestamp();
        return BlockFile.builder()
                .consensusEnd(consensusTimestamp + 1000)
                .consensusStart(consensusTimestamp)
                .index(blockNumber)
                .build();
    }

    private void recordCall(String name, Map<String, Integer> calls) {
        calls.compute(name, (_, value) -> value == null ? 1 : value + 1);
    }

    private ServerStatusDetailResponse serverStatusResponse(long firstBlockNumber, long lastBlockNumber) {
        return ServerStatusDetailResponse.newBuilder()
                .addAvailableRanges(
                        BlockRange.newBuilder().setRangeStart(firstBlockNumber).setRangeEnd(lastBlockNumber))
                .build();
    }

    @SneakyThrows
    private void startServer(
            String name,
            Resources resources,
            ServerStatusDetailResponse statusResponse,
            ResponsesOrError streamResponse) {
        if (servers.containsKey(name)) {
            var server = servers.get(name);
            server.shutdown();
            server.awaitTermination();
        }

        var statusService = new BlockNodeServiceGrpc.BlockNodeServiceImplBase() {
            @Override
            public void serverStatusDetail(
                    final ServerStatusDetailRequest request,
                    final StreamObserver<ServerStatusDetailResponse> responseObserver) {
                recordCall(name, statusCalls);
                responseObserver.onNext(statusResponse);
                responseObserver.onCompleted();
            }
        };
        var streamService = new BlockStreamSubscribeServiceGrpc.BlockStreamSubscribeServiceImplBase() {
            @Override
            public void subscribeBlockStream(
                    SubscribeStreamRequest request, StreamObserver<SubscribeStreamResponse> responseObserver) {
                recordCall(name, streamCalls);

                if (!streamResponse.getResponses().isEmpty()) {
                    streamResponse.getResponses().forEach(responseObserver::onNext);
                    responseObserver.onCompleted();
                } else {
                    responseObserver.onError(streamResponse.getError());
                }
            }
        };

        var server = InProcessServerBuilder.forName(name)
                .addService(statusService)
                .addService(streamService)
                .directExecutor()
                .build()
                .start();
        resources.register(server);
        servers.put(name, server);
    }
}
