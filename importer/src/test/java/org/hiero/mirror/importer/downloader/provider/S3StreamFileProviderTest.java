// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.importer.domain.StreamFileSignature.SignatureStatus.CONSENSUS_REACHED;
import static org.hiero.mirror.importer.domain.StreamFileSignature.SignatureStatus.NOT_FOUND;
import static org.hiero.mirror.importer.downloader.provider.S3StreamFileProvider.SEPARATOR;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static software.amazon.awssdk.core.client.config.SdkAdvancedAsyncClientOption.FUTURE_COMPLETION_EXECUTOR;

import com.hederahashgraph.api.proto.java.NodeAddressBook;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;
import lombok.SneakyThrows;
import org.gaul.s3proxy.S3Proxy;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.importer.ImporterProperties.HederaNetwork;
import org.hiero.mirror.importer.TestUtils;
import org.hiero.mirror.importer.addressbook.ConsensusNode;
import org.hiero.mirror.importer.addressbook.ConsensusNodeService;
import org.hiero.mirror.importer.config.DateRangeCalculator;
import org.hiero.mirror.importer.domain.ConsensusNodeStub;
import org.hiero.mirror.importer.domain.StreamFileSignature.SignatureStatus;
import org.hiero.mirror.importer.downloader.ConsensusValidatorImpl;
import org.hiero.mirror.importer.downloader.NodeSignatureVerifier;
import org.hiero.mirror.importer.downloader.StreamFileNotifier;
import org.hiero.mirror.importer.downloader.block.cutover.CutoverService;
import org.hiero.mirror.importer.downloader.record.RecordDownloaderProperties;
import org.hiero.mirror.importer.downloader.record.RecordFileDownloader;
import org.hiero.mirror.importer.parser.record.sidecar.SidecarProperties;
import org.hiero.mirror.importer.reader.record.CompositeRecordFileReader;
import org.hiero.mirror.importer.reader.record.ProtoRecordFileReader;
import org.hiero.mirror.importer.reader.record.RecordFileReaderImplV1;
import org.hiero.mirror.importer.reader.record.RecordFileReaderImplV2;
import org.hiero.mirror.importer.reader.record.RecordFileReaderImplV5;
import org.hiero.mirror.importer.reader.record.sidecar.SidecarFileReaderImpl;
import org.hiero.mirror.importer.reader.signature.CompositeSignatureFileReader;
import org.hiero.mirror.importer.reader.signature.ProtoSignatureFileReader;
import org.hiero.mirror.importer.reader.signature.SignatureFileReaderV2;
import org.hiero.mirror.importer.reader.signature.SignatureFileReaderV5;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Exception;

final class S3StreamFileProviderTest extends AbstractStreamFileProviderTest {

    // The node directories and the address book's node account IDs both follow the configured shard and realm
    private static final String BAD_NODE_DIRECTORY = StreamType.RECORD.getNodePrefix()
            + EntityId.of(
                    CommonProperties.getInstance().getShard(),
                    CommonProperties.getInstance().getRealm(),
                    3L);
    private static final String FILE1 = "2022-07-13T08_46_08.041986003Z.rcd.gz";
    private static final String FILE1_SIGNATURE = "2022-07-13T08_46_08.041986003Z.rcd_sig";
    private static final String FILE2 = "2022-07-13T08_46_11.304284003Z.rcd.gz";
    private static final int NODE_COUNT = 3;
    private static final String SIGNATURE_SUFFIX = "_sig";
    private static final String SIGNATURE_VERIFICATION_METRIC_NAME =
            "hiero.mirror.importer.stream.signature.verification";

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final StreamFileNotifier streamFileNotifier = mock(StreamFileNotifier.class);

    private S3AsyncClient s3AsyncClient;
    private S3Proxy s3Proxy;

    @Override
    protected String providerPathSeparator() {
        return SEPARATOR;
    }

    @BeforeEach
    @Override
    void setup() {
        super.setup();
        s3Proxy = TestUtils.startS3Proxy(dataPath);
        s3AsyncClient = S3AsyncClient.builder()
                .asyncConfiguration(b -> b.advancedOption(FUTURE_COMPLETION_EXECUTOR, ForkJoinPool.commonPool()))
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .endpointOverride(URI.create("http://localhost:" + s3Proxy.getPort()))
                .forcePathStyle(true)
                .region(Region.of(properties.getRegion()))
                .build();
        streamFileProvider = new S3StreamFileProvider(blockProperties, properties, s3AsyncClient);
        blockStreamTargetRootPath = blockProperties.getBucketName();
        targetRootPath = properties.getBucketName();
    }

    @AfterEach
    @SneakyThrows
    void after() {
        if (s3Proxy != null) {
            s3Proxy.stop();
        }
    }

    /**
     * Runs the real record file download pipeline against three node directories where the first node's signature
     * files are unusable, either because the files themselves are bad or because the source fails to list or return
     * them. The files should still be verified using the signatures of the remaining two nodes.
     */
    @ParameterizedTest(name = "first node has {0} signature files")
    @EnumSource(NodeFailure.class)
    @Timeout(60)
    void downloadWhenNodeSignaturesUnusable(final NodeFailure failure) {
        // given
        final var downloader = createDownloader(failure);
        final var recordFileCaptor = ArgumentCaptor.forClass(RecordFile.class);

        // when
        downloader.download();

        // then
        verify(streamFileNotifier, times(2)).verified(recordFileCaptor.capture());
        assertThat(recordFileCaptor.getAllValues())
                .extracting(RecordFile::getName)
                .containsExactly(FILE1, FILE2);

        final var expectedStatusCounts = new HashMap<String, Double>();
        expectedStatusCounts.put(key(1L, CONSENSUS_REACHED), 2.0);
        expectedStatusCounts.put(key(2L, CONSENSUS_REACHED), 2.0);
        if (failure.usableSignatures > 0) {
            expectedStatusCounts.put(key(0L, CONSENSUS_REACHED), (double) failure.usableSignatures);
        }
        if (failure.usableSignatures < 2) {
            expectedStatusCounts.put(key(0L, NOT_FOUND), 2.0 - failure.usableSignatures);
        }
        assertThat(signatureStatusCounts()).containsExactlyInAnyOrderEntriesOf(expectedStatusCounts);

        // and the bad files left behind in the first node's directory don't affect the next poll
        downloader.download();
        verify(streamFileNotifier, times(2)).verified(any());
    }

    private static String key(final long nodeId, final SignatureStatus status) {
        return nodeId + ":" + status;
    }

    private static S3Exception s3Exception(final int statusCode, final String errorCode) {
        final var errorDetails = AwsErrorDetails.builder()
                .errorCode(errorCode)
                .errorMessage(errorCode)
                .build();
        return (S3Exception) S3Exception.builder()
                .awsErrorDetails(errorDetails)
                .message(errorCode)
                .statusCode(statusCode)
                .build();
    }

    /**
     * Wraps the client so that requests for the first node's directory fail the way the given failure dictates, while
     * requests for the other nodes reach the S3Proxy untouched.
     */
    private static S3AsyncClient withSourceFailure(final S3AsyncClient delegate, final NodeFailure failure) {
        return new S3AsyncClient() {
            @Override
            public void close() {
                delegate.close();
            }

            @Override
            public <T> CompletableFuture<T> getObject(
                    final GetObjectRequest request, final AsyncResponseTransformer<GetObjectResponse, T> transformer) {
                final var key = request.key();
                if (!key.contains(BAD_NODE_DIRECTORY)
                        || !key.endsWith(SIGNATURE_SUFFIX)
                        || (failure == NodeFailure.GET_SERVER_ERROR_FIRST_FILE && !key.endsWith(FILE1_SIGNATURE))) {
                    return delegate.getObject(request, transformer);
                }

                return switch (failure) {
                    case GET_ACCESS_DENIED -> CompletableFuture.failedFuture(s3Exception(403, "AccessDenied"));
                    case GET_ARCHIVED -> CompletableFuture.failedFuture(s3Exception(403, "InvalidObjectState"));
                    case GET_SERVER_ERROR, GET_SERVER_ERROR_FIRST_FILE ->
                        CompletableFuture.failedFuture(s3Exception(500, "InternalError"));
                    default -> delegate.getObject(request, transformer);
                };
            }

            @Override
            public CompletableFuture<ListObjectsV2Response> listObjectsV2(final ListObjectsV2Request request) {
                if (!request.prefix().contains(BAD_NODE_DIRECTORY)) {
                    return delegate.listObjectsV2(request);
                }

                return switch (failure) {
                    case LIST_ACCESS_DENIED -> CompletableFuture.failedFuture(s3Exception(403, "AccessDenied"));
                    case LIST_THROWS -> throw new IllegalStateException("Unable to list node directory");
                    default -> delegate.listObjectsV2(request);
                };
            }

            @Override
            public String serviceName() {
                return delegate.serviceName();
            }
        };
    }

    @SneakyThrows
    private static void write(final Path file, final byte[] bytes) {
        Files.write(file, bytes);
    }

    @SneakyThrows
    private void applyFailure(final Path nodePath, final NodeFailure failure) {
        final List<Path> signatures;
        try (final var files = Files.list(nodePath)) {
            signatures = files.filter(f -> f.getFileName().toString().endsWith(SIGNATURE_SUFFIX))
                    .sorted()
                    .toList();
        }
        assertThat(signatures).hasSize(2);
        final var garbage = "not a signature file".getBytes(StandardCharsets.UTF_8);

        switch (failure) {
            case EMPTY -> signatures.forEach(s -> write(s, new byte[0]));
            case GARBAGE -> signatures.forEach(s -> write(s, garbage));
            case TRUNCATED -> {
                for (final var signature : signatures) {
                    write(signature, Arrays.copyOf(Files.readAllBytes(signature), 48));
                }
            }
            case EMPTY_AND_GARBAGE -> {
                write(signatures.getFirst(), new byte[0]);
                write(signatures.getLast(), garbage);
            }
            case EXTRA_BAD_FILES -> {
                // The node's valid signature files are kept, so its valid files should still be used
                write(nodePath.resolve("2022-07-13T08_46_07.000000000Z.rcd_sig"), new byte[0]);
                write(nodePath.resolve("2022-07-13T08_46_09.000000000Z.rcd_sig"), garbage);
                write(nodePath.resolve("2022-07-13T08_46_10_invalid.rcd_sig"), garbage);
            }
            default -> {
                // The files are intact, the source fails to list or return them instead
            }
        }
    }

    private RecordFileDownloader createDownloader(final NodeFailure failure) {
        // Avoid the demo network's polling shortcut while keeping the bucket that was already set up
        properties.setBucketName(targetRootPath);
        importerProperties.setNetwork(HederaNetwork.TESTNET);
        properties.init();

        final var fileCopier = createDefaultFileCopier();
        fileCopier.copy();
        applyFailure(fileCopier.getTo().resolve(BAD_NODE_DIRECTORY), failure);

        final var consensusNodeService = mock(ConsensusNodeService.class);
        final var cutoverService = mock(CutoverService.class);
        final var nodes = loadNodes();
        when(consensusNodeService.getNodes()).thenReturn(nodes);
        doAnswer(invocation -> {
                    invocation.<Runnable>getArgument(1).run();
                    return null;
                })
                .when(cutoverService)
                .get(eq(StreamType.RECORD), any(Runnable.class));

        final var sidecarProperties = new SidecarProperties();
        sidecarProperties.setEnabled(true);
        final var s3Client = failure.sourceFailure ? withSourceFailure(s3AsyncClient, failure) : s3AsyncClient;
        final var s3StreamFileProvider = new S3StreamFileProvider(blockProperties, properties, s3Client);

        return new RecordFileDownloader(
                consensusNodeService,
                cutoverService,
                new RecordDownloaderProperties(properties),
                importerProperties,
                meterRegistry,
                mock(DateRangeCalculator.class),
                new NodeSignatureVerifier(new ConsensusValidatorImpl(properties)),
                new SidecarFileReaderImpl(properties),
                sidecarProperties,
                new CompositeSignatureFileReader(
                        new SignatureFileReaderV2(), new SignatureFileReaderV5(), new ProtoSignatureFileReader()),
                streamFileNotifier,
                new CompositeStreamFileProvider(properties, List.of(s3StreamFileProvider)),
                new CompositeRecordFileReader(
                        new RecordFileReaderImplV1(),
                        new RecordFileReaderImplV2(),
                        new RecordFileReaderImplV5(),
                        new ProtoRecordFileReader(properties)));
    }

    @SneakyThrows
    private List<ConsensusNode> loadNodes() {
        final var path =
                TestUtils.getResource("addressbook/test-v6-sidecar-4n.bin").toPath();
        final var addressBook = NodeAddressBook.parseFrom(Files.readAllBytes(path));
        final var nodes = new ArrayList<ConsensusNode>();

        for (final var nodeAddress : addressBook.getNodeAddressList().subList(0, NODE_COUNT)) {
            final var entry = AddressBookEntry.builder()
                    .publicKey(nodeAddress.getRSAPubKey())
                    .build();
            final var nodeAccountId = EntityId.of(nodeAddress.getNodeAccountId());
            nodes.add(ConsensusNodeStub.builder()
                    .nodeAccountId(nodeAccountId)
                    .nodeId(nodeAccountId.getNum() - 3)
                    .publicKey(entry.getPublicKeyObject())
                    .stake(1L)
                    .totalStake(NODE_COUNT)
                    .build());
        }

        return nodes;
    }

    private Map<String, Double> signatureStatusCounts() {
        return meterRegistry.find(SIGNATURE_VERIFICATION_METRIC_NAME).counters().stream()
                .collect(Collectors.toMap(
                        c -> key(
                                Long.parseLong(c.getId().getTag("node")),
                                SignatureStatus.valueOf(c.getId().getTag("status"))),
                        Counter::count));
    }

    private enum NodeFailure {
        EMPTY(false, 0),
        EMPTY_AND_GARBAGE(false, 0),
        EXTRA_BAD_FILES(false, 2),
        GARBAGE(false, 0),
        GET_ACCESS_DENIED(true, 0),
        GET_ARCHIVED(true, 0),
        GET_SERVER_ERROR(true, 0),
        GET_SERVER_ERROR_FIRST_FILE(true, 1),
        LIST_ACCESS_DENIED(true, 0),
        LIST_THROWS(true, 0),
        TRUNCATED(false, 0);

        // Whether the source fails as opposed to the files being bad, which only the S3 client wrapper can simulate
        private final boolean sourceFailure;
        // How many of the node's two valid signature files should still count towards consensus
        private final int usableSignatures;

        NodeFailure(final boolean sourceFailure, final int usableSignatures) {
            this.sourceFailure = sourceFailure;
            this.usableSignatures = usableSignatures;
        }
    }
}
