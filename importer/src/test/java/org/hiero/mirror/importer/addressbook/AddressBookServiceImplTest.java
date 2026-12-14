// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.addressbook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.importer.config.CacheConfiguration.CACHE_NAME;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import com.hederahashgraph.api.proto.java.NodeAddress;
import com.hederahashgraph.api.proto.java.NodeAddressBook;
import com.hederahashgraph.api.proto.java.ServiceEndpoint;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.hiero.mirror.common.domain.addressbook.AddressBook;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.common.domain.addressbook.AddressBookServiceEndpoint;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.file.FileData;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.importer.FileCopier;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.ImporterProperties.ConsensusMode;
import org.hiero.mirror.importer.config.CacheConfiguration;
import org.hiero.mirror.importer.exception.InvalidDatasetException;
import org.hiero.mirror.importer.repository.AddressBookEntryRepository;
import org.hiero.mirror.importer.repository.AddressBookRepository;
import org.hiero.mirror.importer.repository.AddressBookServiceEndpointRepository;
import org.hiero.mirror.importer.repository.FileDataRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.platform.commons.util.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.ResourceUtils;

@RequiredArgsConstructor
class AddressBookServiceImplTest extends ImporterIntegrationTest {

    private static final NodeAddressBook UPDATED = addressBook(10, 2);
    private static final NodeAddressBook FINAL = addressBook(15, 2);
    private static final int TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT = 4;
    private static final String BASE_ACCOUNT_ID = "0.0.";
    private static final int BASE_PORT = 50211;
    private static final long T1 = 1767117600294393897L;
    private static byte[] initialAddressBookBytes;
    private static byte[] initialAddressBookBytesT1;

    private final AddressBookEntryRepository addressBookEntryRepository;
    private final AddressBookRepository addressBookRepository;
    private final AddressBookService addressBookService;
    private final AddressBookServiceEndpointRepository addressBookServiceEndpointRepository;

    @Qualifier(CacheConfiguration.CACHE_ADDRESS_BOOK)
    private final CacheManager cacheManager;

    private final FileDataRepository fileDataRepository;
    private final ImporterProperties importerProperties;

    @TempDir
    private Path dataPath;

    @Value("classpath:addressbook")
    private Path testPath;

    private static Instant instantFromNanos(long epochNanos) {
        return Instant.ofEpochSecond(0, epochNanos);
    }

    @SuppressWarnings("deprecation")
    private static NodeAddressBook addressBook(int size, int endPointSize) {
        var builder = NodeAddressBook.newBuilder();
        for (int i = 0; i < size; ++i) {
            long nodeId = 3 + i;
            var nodeAccountId = DOMAIN_BUILDER.entityNum(nodeId);
            var nodeAddressBuilder = NodeAddress.newBuilder()
                    .setIpAddress(ByteString.copyFromUtf8("127.0.0." + nodeId))
                    .setPortno((int) nodeId)
                    .setNodeId(nodeId)
                    .setMemo(ByteString.copyFromUtf8(nodeAccountId.toString()))
                    .setNodeAccountId(nodeAccountId.toAccountID())
                    .setNodeCertHash(ByteString.copyFromUtf8("nodeCertHash"))
                    .setRSAPubKey("rsa+public/key");

            // add service endpoints
            if (endPointSize > 0) {
                List<ServiceEndpoint> serviceEndpoints = new ArrayList<>();
                for (int j = 1; j <= endPointSize; ++j) {
                    serviceEndpoints.add(ServiceEndpoint.newBuilder()
                            .setIpAddressV4(ByteString.copyFrom(new byte[] {127, 0, 0, (byte) j}))
                            .setPort(443 + j)
                            .setDomainName("")
                            .build());
                }
                nodeAddressBuilder.addAllServiceEndpoint(serviceEndpoints);
            }

            builder.addNodeAddress(nodeAddressBuilder.build());
        }
        return builder.build();
    }

    @BeforeAll
    static void setupAll() throws IOException {
        Path addressBookPath =
                ResourceUtils.getFile("classpath:addressbook/testnet").toPath();
        initialAddressBookBytes = Files.readAllBytes(addressBookPath);
        initialAddressBookBytesT1 = Files.readAllBytes(
                ResourceUtils.getFile("classpath:addressbook/testnet-" + T1).toPath());
    }

    @BeforeEach
    void setup() {
        importerProperties.setInitialAddressBook(null);
    }

    private FileData createFileData(
            byte[] contents, long consensusTimeStamp, boolean is102, TransactionType transactionType) {
        EntityId entityId = is102 ? systemEntity.addressBookFile102() : systemEntity.addressBookFile101();
        return new FileData(consensusTimeStamp, contents, entityId, transactionType.getProtoId());
    }

    private FileData store(byte[] contents, long consensusTimeStamp, boolean is102) {
        FileData fileData = createFileData(contents, consensusTimeStamp, is102, TransactionType.FILEUPDATE);
        return fileDataRepository.save(fileData);
    }

    private void update(byte[] contents, long consensusTimeStamp, boolean is102) {
        FileData fileData = createFileData(contents, consensusTimeStamp, is102, TransactionType.FILEUPDATE);
        addressBookService.update(fileData);
    }

    private void append(byte[] contents, long consensusTimeStamp, boolean is102) {
        FileData fileData = createFileData(contents, consensusTimeStamp, is102, TransactionType.FILEAPPEND);
        addressBookService.update(fileData);
    }

    @Test
    void startupWithOtherNetworkIncorrectInitialAddressBookPath() {
        importerProperties.setInitialAddressBook(dataPath.resolve("test-v1"));
        assertThrows(IllegalStateException.class, addressBookService::getCurrent);
        assertEquals(0, addressBookRepository.count());
    }

    @Test
    void startupWithDefaultNetwork() {
        // init address book and verify initial state
        assertEquals(0, addressBookEntryRepository.count());
        assertEquals(0, addressBookRepository.count());

        AddressBook addressBook = addressBookService.getCurrent();

        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(1L);
        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @Test
    void startupWithOtherNetwork() {
        // copy other addressbook to file system
        FileCopier fileCopier = FileCopier.create(testPath, dataPath)
                .from("")
                .filterFiles("test-v1")
                .to("");
        fileCopier.copy();

        importerProperties.setInitialAddressBook(dataPath.resolve("test-v1"));
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(1L);
        assertEquals(1, addressBookRepository.count());
    }

    @Test
    @Transactional
    void updateCompleteFile() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        long addressBookConsensusTimeStamp = 5L;
        update(addressBookBytes, addressBookConsensusTimeStamp, true);

        // assert current addressBook is updated
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(addressBookConsensusTimeStamp + 1);
        assertAddressBook(addressBook, UPDATED);

        // assert repositories contain updates
        assertAddressBookData(UPDATED.toByteArray(), addressBookConsensusTimeStamp + 1);
        assertEquals(2, addressBookRepository.count());
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + UPDATED.getNodeAddressCount(),
                addressBookEntryRepository.count());
    }

    @Test
    @Transactional
    void updateFileWithNoNodes() {
        long consensusTimeStamp = domainBuilder.timestamp();
        final var nodeAddressBook = NodeAddressBook.newBuilder().build();
        update(nodeAddressBook.toByteArray(), consensusTimeStamp, true);
        assertThat(addressBookRepository.findById(consensusTimeStamp + 1)).isEmpty();
    }

    @Test
    @Transactional
    void updateFileWithNoValidEntry() {
        long consensusTimeStamp = domainBuilder.timestamp();
        final var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(NodeAddress.newBuilder())
                .build();
        update(nodeAddressBook.toByteArray(), consensusTimeStamp, true);
        assertThat(addressBookRepository.findById(consensusTimeStamp + 1)).isEmpty();
    }

    @Test
    void appendFileWithoutFileCreateOrUpdate() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookPartial = Arrays.copyOfRange(addressBookBytes, 0, index);

        assertDoesNotThrow(() -> append(addressBookPartial, 8L, true));
        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());
    }

    @Test
    void updatePartialFile() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookPartial = Arrays.copyOfRange(addressBookBytes, 0, index);

        update(addressBookPartial, 5L, true);

        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @Test
    @Transactional
    void appendCompleteFile() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 3;
        byte[] addressBookBytes1 = Arrays.copyOfRange(addressBookBytes, 0, index);
        byte[] addressBookBytes2 = Arrays.copyOfRange(addressBookBytes, index, index * 2);
        byte[] addressBookBytes3 = Arrays.copyOfRange(addressBookBytes, index * 2, addressBookBytes.length);

        update(addressBookBytes1, 2L, true);
        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        append(addressBookBytes2, 3L, true);
        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        long addressBookConsensusTimeStamp = 5L;
        append(addressBookBytes3, addressBookConsensusTimeStamp, true);
        assertAddressBook(addressBookService.getCurrent(), UPDATED);

        assertAddressBookData(addressBookBytes, addressBookConsensusTimeStamp + 1);

        assertEquals(2, addressBookRepository.count());
        assertEquals(
                UPDATED.getNodeAddressCount() + TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT,
                addressBookEntryRepository.count());

        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(6L);
        assertThat(addressBook.getEntries()).hasSize(UPDATED.getNodeAddressCount());
    }

    @Test
    void appendPartialFile() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookBytes1 = Arrays.copyOfRange(addressBookBytes, 0, index);
        update(addressBookBytes1, 2L, true);

        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @Test
    void ignoreEmptyByteArray() {
        update(new byte[] {}, 2L, true);
        append(new byte[] {}, 3L, true);

        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());
        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            234, false
            101, true
            102, true
            """)
    void isAddressBook(long fileNum, boolean expected) {
        assertThat(addressBookService.isAddressBook(domainBuilder.entityNum(fileNum)))
                .isEqualTo(expected);
    }

    @Test
    @Transactional
    void verifyAddressBookUpdateAcrossSessions() {
        // create network book, perform an update and append
        byte[] addressBookBytes = FINAL.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookBytes1 = Arrays.copyOfRange(addressBookBytes, 0, index);
        byte[] addressBookBytes2 = Arrays.copyOfRange(addressBookBytes, index, addressBookBytes.length);

        update(addressBookBytes1, 2L, true);

        // create new address book and submit another append to complete file
        addressBookService.getCurrent();

        long addressBookConsensusTimeStamp = 3L;
        append(addressBookBytes2, addressBookConsensusTimeStamp, true);

        // verify valid address book and repository update
        AddressBook addressBook = addressBookService.getCurrent();
        assertAddressBook(addressBook, FINAL);
        assertAddressBookData(FINAL.toByteArray(), addressBookConsensusTimeStamp + 1);
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(addressBookConsensusTimeStamp + 1);
    }

    @Test
    @Transactional
    void appendCompleteFileAcrossFileIds() {
        // file 102 update contents to be split over 1 update and 1 append operation
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookBytes1 = Arrays.copyOfRange(addressBookBytes, 0, index);
        byte[] addressBookBytes2 = Arrays.copyOfRange(addressBookBytes, index, addressBookBytes.length);

        // file 101 update contents to be split over 1 update and 1 append operation
        byte[] addressBook101Bytes = FINAL.toByteArray();
        int index101 = addressBook101Bytes.length / 2;
        byte[] addressBook101Bytes1 = Arrays.copyOfRange(addressBook101Bytes, 0, index101);
        byte[] addressBook101Bytes2 = Arrays.copyOfRange(addressBook101Bytes, index101, addressBook101Bytes.length);

        // init address book and verify initial state
        assertEquals(0, addressBookEntryRepository.count());
        assertEquals(0, addressBookRepository.count());

        // perform file 102 first update and confirm no change to current address book and nodes addresses
        update(addressBookBytes1, 2L, true); // fileID 102
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
        assertEquals(1, addressBookRepository.count()); // initial

        addressBookService.getCurrent();

        update(addressBook101Bytes1, 3L, false);
        long addressBook101ConsensusTimeStamp = 5L;
        append(addressBook101Bytes2, addressBook101ConsensusTimeStamp, false);

        // verify partial bytes match 101 complete address book update
        assertAddressBookData(FINAL.toByteArray(), addressBook101ConsensusTimeStamp + 1);
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + FINAL.getNodeAddressCount(), addressBookEntryRepository.count());
        assertEquals(2, addressBookRepository.count());

        // verify current address book bytes still match original load and not 101 update and append
        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        // perform file 102 append
        long addressBook102ConsensusTimeStamp = 7L;
        append(addressBookBytes2, addressBook102ConsensusTimeStamp, true);

        // verify address book and node addresses are updated
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(addressBook102ConsensusTimeStamp + 1);
        assertAddressBook(addressBookService.getCurrent(), UPDATED);

        // 15 (101 update) + 12 (102 update)
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + UPDATED.getNodeAddressCount() + FINAL.getNodeAddressCount(),
                addressBookEntryRepository.count());
        assertAddressBookData(UPDATED.toByteArray(), addressBook102ConsensusTimeStamp + 1);
        assertEquals(3, addressBookRepository.count());
    }

    @Test
    void verify102AddressBookEndPointsAreSet() {
        long initialTimestamp = 5L;
        byte[] addressBookBytes = UPDATED.toByteArray();
        update(addressBookBytes, initialTimestamp, true);

        assertThat(addressBookRepository.findById(initialTimestamp + 1))
                .get()
                .returns(addressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile102(), AddressBook::getFileId)
                .returns(UPDATED.getNodeAddressCount(), AddressBook::getNodeCount)
                .returns(initialTimestamp + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, UPDATED));

        final var previousAddressBook =
                addressBookRepository.findById(initialTimestamp + 1).orElseThrow();

        long newTimestamp = 10L;
        byte[] newAddressBookBytes = FINAL.toByteArray();
        update(newAddressBookBytes, newTimestamp, true);

        assertThat(addressBookRepository.findById(newTimestamp + 1))
                .get()
                .returns(newAddressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile102(), AddressBook::getFileId)
                .returns(newTimestamp + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, FINAL));

        assertEquals(3, addressBookRepository.count()); // bootstrap, UPDATED and FINAL
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + UPDATED.getNodeAddressCount() + FINAL.getNodeAddressCount(),
                addressBookEntryRepository.count());

        // verify only the end consensus timestamp of the previous address book changed
        previousAddressBook.setEndConsensusTimestamp(newTimestamp);
        assertThat(addressBookRepository.findById(initialTimestamp + 1))
                .get()
                .isEqualTo(previousAddressBook)
                .extracting(AddressBook::getEntries)
                .usingRecursiveComparison()
                .ignoringCollectionOrder()
                .ignoringFieldsOfTypes(AtomicReference.class)
                .isEqualTo(previousAddressBook.getEntries());
    }

    @Test
    void verify101AddressBookEndPointsAreSet() {
        long initialTimestamp = 5L;
        byte[] addressBookBytes = UPDATED.toByteArray();
        update(addressBookBytes, initialTimestamp, false);

        assertThat(addressBookRepository.findById(initialTimestamp + 1))
                .get()
                .returns(addressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile101(), AddressBook::getFileId)
                .returns(initialTimestamp + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, UPDATED));

        final var previousAddressBook =
                addressBookRepository.findById(initialTimestamp + 1).orElseThrow();

        long newTimestamp = 10L;
        byte[] newAddressBookBytes = FINAL.toByteArray();
        update(newAddressBookBytes, newTimestamp, false);

        assertThat(addressBookRepository.findById(newTimestamp + 1))
                .get()
                .returns(newAddressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile101(), AddressBook::getFileId)
                .returns(newTimestamp + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, FINAL));

        assertEquals(3, addressBookRepository.count()); // bootstrap, UPDATED and FINAL
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + UPDATED.getNodeAddressCount() + FINAL.getNodeAddressCount(),
                addressBookEntryRepository.count());

        // verify only the end consensus timestamp of the previous address book changed
        previousAddressBook.setEndConsensusTimestamp(newTimestamp);
        assertThat(addressBookRepository.findById(initialTimestamp + 1))
                .get()
                .isEqualTo(previousAddressBook)
                .extracting(AddressBook::getEntries)
                .usingRecursiveComparison()
                .ignoringCollectionOrder()
                .ignoringFieldsOfTypes(AtomicReference.class)
                .isEqualTo(previousAddressBook.getEntries());
    }

    @Test
    void invalidInitialRealm() {
        commonProperties.setRealm(1000L);
        assertThatThrownBy(() -> addressBookService.getCurrent())
                .isInstanceOf(InvalidDatasetException.class)
                .hasMessageContaining("Unable to load starting address book");
    }

    @Test
    void invalidInitialShard() {
        commonProperties.setShard(1000L);
        assertThatThrownBy(() -> addressBookService.getCurrent())
                .isInstanceOf(InvalidDatasetException.class)
                .hasMessageContaining("Unable to load starting address book");
    }

    @Test
    @Transactional
    void invalidRealm() {
        var addressBook = addressBookService.getCurrent();
        assertThat(addressBook).isNotNull();

        var badAddressBook = UPDATED.toBuilder();
        badAddressBook
                .getNodeAddressBuilderList()
                .forEach(n -> n.setNodeAccountId(n.getNodeAccountIdBuilder().setRealmNum(1000L)));
        update(badAddressBook.build().toByteArray(), 2L, true);

        assertThat(addressBookService.getCurrent()).isEqualTo(addressBook);
        assertThat(addressBookRepository.count()).isOne();
    }

    @Test
    void verify101DoesntUpdate102() {
        long timestamp102 = 2L;
        byte[] addressBookBytes102 = UPDATED.toByteArray();
        update(addressBookBytes102, timestamp102, true);

        assertThat(addressBookRepository.findById(timestamp102 + 1))
                .get()
                .returns(addressBookBytes102, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile102(), AddressBook::getFileId)
                .returns(timestamp102 + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, UPDATED));

        long timestamp101 = 10L;
        byte[] addressBookBytes101 = FINAL.toByteArray();
        update(addressBookBytes101, timestamp101, false);

        assertThat(addressBookRepository.findById(timestamp101 + 1))
                .get()
                .returns(addressBookBytes101, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile101(), AddressBook::getFileId)
                .returns(timestamp101 + 1, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp)
                .satisfies(a -> assertAddressBook(a, FINAL));
    }

    @SuppressWarnings("deprecation")
    @Test
    @Transactional
    void verifyAddressBookWithMissingFields() {
        // Given
        var nodeAccountId = domainBuilder.entityId();
        var ipAddress = "127.0.0.1";
        var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(NodeAddress.newBuilder()
                        .setIpAddress(ByteString.copyFromUtf8(ipAddress))
                        .setNodeAccountId(nodeAccountId.toAccountID()))
                .build();
        byte[] addressBookBytes = nodeAddressBook.toByteArray();
        long consensusTimeStamp = 5L;

        // When
        update(addressBookBytes, consensusTimeStamp - 1, true);

        // Then
        assertAddressBookData(addressBookBytes, consensusTimeStamp);
        softly.assertThat(addressBookService.getCurrent())
                .isNotNull()
                .extracting(AddressBook::getEntries, InstanceOfAssertFactories.collection(AddressBookEntry.class))
                .hasSize(nodeAddressBook.getNodeAddressCount())
                .first()
                .returns("", AddressBookEntry::getDescription)
                .returns(null, AddressBookEntry::getMemo)
                .returns(nodeAccountId, AddressBookEntry::getNodeAccountId)
                .returns(null, AddressBookEntry::getNodeCertHash)
                .returns(0L, AddressBookEntry::getNodeId)
                .returns("", AddressBookEntry::getPublicKey)
                .returns(consensusTimeStamp, AddressBookEntry::getConsensusTimestamp)
                .returns(0L, AddressBookEntry::getStake)
                .extracting(
                        AddressBookEntry::getServiceEndpoints,
                        InstanceOfAssertFactories.set(AddressBookServiceEndpoint.class))
                .hasSize(1)
                .first()
                .returns(0L, AddressBookServiceEndpoint::getNodeId)
                .returns("", AddressBookServiceEndpoint::getDomainName)
                .returns(ipAddress, AddressBookServiceEndpoint::getIpAddressV4)
                .returns(consensusTimeStamp, AddressBookServiceEndpoint::getConsensusTimestamp)
                .returns(0, AddressBookServiceEndpoint::getPort);
    }

    @Test
    @Transactional
    void verifyAddressBookWithMalformedNodeCertHash() {
        // Given - a node cert hash whose bytes are not valid UTF-8
        final var nodeAccountId = domainBuilder.entityId();
        final var malformedCertHash = ByteString.copyFrom(new byte[] {(byte) 0xff, (byte) 0xfe, (byte) 0xfd});
        final var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(NodeAddress.newBuilder()
                        .setIpAddress(ByteString.copyFromUtf8("127.0.0.1"))
                        .setNodeAccountId(nodeAccountId.toAccountID())
                        .setNodeCertHash(malformedCertHash))
                .build();
        final byte[] addressBookBytes = nodeAddressBook.toByteArray();
        final long consensusTimeStamp = 5L;

        // When
        update(addressBookBytes, consensusTimeStamp - 1, true);

        // Then - the entry is persisted with a null cert hash
        assertAddressBookData(addressBookBytes, consensusTimeStamp);
        softly.assertThat(addressBookService.getCurrent())
                .isNotNull()
                .extracting(AddressBook::getEntries, InstanceOfAssertFactories.collection(AddressBookEntry.class))
                .hasSize(nodeAddressBook.getNodeAddressCount())
                .first()
                .returns(nodeAccountId, AddressBookEntry::getNodeAccountId)
                .returns(null, AddressBookEntry::getNodeCertHash);
    }

    @SuppressWarnings("deprecation")
    @Test
    @Transactional
    void verifyAddressBookWithMissingNodeAccount() {
        // Given
        var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(NodeAddress.newBuilder()
                        .setIpAddress(ByteString.copyFromUtf8("127.0.0.1"))
                        .setMemo(ByteString.copyFromUtf8("memo")))
                .build();
        byte[] addressBookBytes = nodeAddressBook.toByteArray();
        long consensusTimeStamp = 5L;
        var current = addressBookService.getCurrent();

        // When
        update(addressBookBytes, consensusTimeStamp - 1, true);

        // Then
        assertThat(addressBookService.getCurrent()).isEqualTo(current);
    }

    @Test
    void verifyGetCurrentCallPopulatesInitialAddressBook() {
        assertEquals(0, addressBookRepository.count());

        assertThat(addressBookService.getCurrent())
                .returns(initialAddressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile102(), AddressBook::getFileId)
                .returns(1L, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp);
        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @Test
    void verifyUpdateCallPopulatesInitialAddressBook() {
        byte[] addressBookBytes = UPDATED.toByteArray();
        int index = addressBookBytes.length / 2;
        byte[] addressBookPartial = Arrays.copyOfRange(addressBookBytes, 0, index);

        assertEquals(0, addressBookRepository.count());
        update(addressBookPartial, 2L, false);

        assertThat(addressBookService.getCurrent())
                .returns(initialAddressBookBytes, AddressBook::getFileData)
                .returns(systemEntity.addressBookFile102(), AddressBook::getFileId)
                .returns(1L, AddressBook::getStartConsensusTimestamp)
                .returns(null, AddressBook::getEndConsensusTimestamp);
        assertEquals(1, addressBookRepository.count());
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT, addressBookEntryRepository.count());
    }

    @Test
    void verifyAddressBookMigrationInitiatedByDownloader() {
        byte[] addressBookBytes1 = UPDATED.toByteArray();
        store(addressBookBytes1, 2L, false);

        byte[] addressBookBytes2 = UPDATED.toByteArray();
        store(addressBookBytes2, 3L, true);

        byte[] addressBookBytes3 = FINAL.toByteArray();
        store(addressBookBytes3, 4L, false);

        byte[] addressBookBytes4 = FINAL.toByteArray();
        store(addressBookBytes4, 5L, true);

        // migration
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(6L);
        assertAddressBook(addressBook, FINAL);

        assertEquals(4, fileDataRepository.count());
        assertEquals(5, addressBookRepository.count()); // initial plus 4 files
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT
                        + (UPDATED.getNodeAddressCount() * 2L)
                        + (FINAL.getNodeAddressCount() * 2L),
                addressBookEntryRepository.count());
    }

    @Test
    void verifyAddressBookMigrationInitiatedByParser() {
        byte[] addressBookBytes1 = UPDATED.toByteArray();
        store(addressBookBytes1, 2L, false);

        byte[] addressBookBytes2 = UPDATED.toByteArray();
        store(addressBookBytes2, 3L, true);

        byte[] addressBookBytes3 = FINAL.toByteArray();
        store(addressBookBytes3, 4L, false);

        byte[] addressBookBytes4 = FINAL.toByteArray();
        store(addressBookBytes4, 5L, true);

        // migration
        int addressBook5NodeCount = 20;
        byte[] addressBookBytes5 = addressBook(addressBook5NodeCount, 0).toByteArray();
        addressBookService.update(createFileData(addressBookBytes5, 6L, true, TransactionType.FILEUPDATE));

        assertEquals(5, fileDataRepository.count());
        assertEquals(6, addressBookRepository.count()); // initial plus 5 files
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT
                        + (UPDATED.getNodeAddressCount() * 2L)
                        + (FINAL.getNodeAddressCount() * 2L)
                        + addressBook5NodeCount,
                addressBookEntryRepository.count());
    }

    @Test
    void verifyAddressBookWithServiceEndpointsOnly() throws UnknownHostException {
        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 4;

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            nodeAddressList.add(getNodeAddress(
                    i,
                    BASE_ACCOUNT_ID + i,
                    null,
                    List.of(
                            String.format("127.0.%d.1", i),
                            String.format("127.0.%d.2", i),
                            String.format("127.0.%d.3", i),
                            String.format("127.0.%d.4", i))));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, false);

        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @Test
    void verifyAddressBookWithDeprecatedIpOnly() throws UnknownHostException {

        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 1;

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            nodeAddressList.add(getNodeAddress(i, BASE_ACCOUNT_ID + i, String.format("127.0.%d.0", i), List.of()));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, false);

        assertArrayEquals(
                initialAddressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @SneakyThrows
    @Test
    void verifyAddressBookWithDeprecatedIpAndServiceEndpoints() {
        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 5; // deprecated ip + service endpoints

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            nodeAddressList.add(getNodeAddress(
                    i,
                    BASE_ACCOUNT_ID + i,
                    String.format("127.0.%d.0", i),
                    List.of(
                            String.format("127.0.%d.1", i),
                            String.format("127.0.%d.2", i),
                            String.format("127.0.%d.3", i),
                            String.format("127.0.%d.4", i))));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, true);

        assertArrayEquals(addressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @SneakyThrows
    @Test
    void verifyAddressBookWitDomainName() {
        var domainName = "localhost";
        var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(NodeAddress.newBuilder()
                        .addServiceEndpoint(ServiceEndpoint.newBuilder()
                                .setDomainName(domainName)
                                .setPort(BASE_PORT))
                        .setNodeId(0L)
                        .setNodeAccountId(domainBuilder.entityId().toAccountID()))
                .build();

        var path = dataPath.resolve("addressbook.bin");
        var bytes = nodeAddressBook.toByteArray();
        Files.write(path, bytes);
        importerProperties.setInitialAddressBook(path);

        assertThat(addressBookService.migrate())
                .extracting(AddressBook::getEntries, InstanceOfAssertFactories.collection(AddressBookEntry.class))
                .hasSize(1)
                .first()
                .extracting(
                        AddressBookEntry::getServiceEndpoints,
                        InstanceOfAssertFactories.set(AddressBookServiceEndpoint.class))
                .hasSize(1)
                .first()
                .returns("", AddressBookServiceEndpoint::getIpAddressV4)
                .returns(BASE_PORT, AddressBookServiceEndpoint::getPort)
                .returns(domainName, AddressBookServiceEndpoint::getDomainName);
        assertThat(addressBookRepository.count()).isOne();
    }

    // Early address books set every node id to 0, so each entry's node id is derived from its account
    @SneakyThrows
    @Test
    void verifyEarlyAddressBookEndpointsUseEntryNodeId() {
        final var nodeAddressBook = NodeAddressBook.newBuilder()
                .addNodeAddress(earlyNodeAddress(3, "127.0.0.3"))
                .addNodeAddress(earlyNodeAddress(4, "127.0.0.4"))
                .build();
        final var path = dataPath.resolve("addressbook.bin");
        Files.write(path, nodeAddressBook.toByteArray());
        importerProperties.setInitialAddressBook(path);

        addressBookService.migrate();
        cacheManager.getCache(CACHE_NAME).clear();

        assertThat(jdbcOperations.queryForList(
                        "select node_id from address_book_service_endpoint order by ip_address_v4", Long.class))
                .containsExactly(0L, 1L);
        assertThat(addressBookService.getCurrent().getEntries())
                .hasSize(2)
                .allSatisfy(entry -> assertThat(entry.getServiceEndpoints())
                        .singleElement()
                        .returns(entry.getNodeId(), AddressBookServiceEndpoint::getNodeId)
                        .returns("127.0.0." + (entry.getNodeId() + 3), AddressBookServiceEndpoint::getIpAddressV4));
    }

    @Test
    void verifyDuplicateNodeAddressPerNodeIdAreCollapsed() throws UnknownHostException {
        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 6; // deprecated ip, service endpoints, deprecated ip + service endpoints

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            // deprecated ip
            nodeAddressList.add(getNodeAddress(i, BASE_ACCOUNT_ID + i, String.format("127.0.%d.0", i), List.of()));

            // subset of only service endpoints
            nodeAddressList.add(getNodeAddress(
                    i,
                    BASE_ACCOUNT_ID + i,
                    null,
                    List.of(String.format("127.0.%d.1", i), String.format("127.0.%d.2", i))));

            // another deprecated ip and more service endpoints
            nodeAddressList.add(getNodeAddress(
                    i,
                    BASE_ACCOUNT_ID + i,
                    String.format("128.0.%d.0", i),
                    List.of(String.format("127.0.%d.3", i), String.format("127.0.%d.4", i))));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, true);

        assertArrayEquals(addressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @Test
    void verifyEmptyDeprecatedMemo() throws UnknownHostException {

        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 1; // service endpoint

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            // empty deprecated ip
            nodeAddressList.add(getNodeAddress(i, "", null, List.of(String.format("127.0.%d.0", i))));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, true);

        assertArrayEquals(addressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @Test
    void verifyDuplicateEndpointsPerNodeAddressAreCollapsed() throws UnknownHostException {

        List<NodeAddress> nodeAddressList = new ArrayList<>();
        int nodeAccountStart = 3;
        int addressBookEntries = 5;
        int numEndpointsPerNode = 3; // 127.0.<nodeId>.0, 127.0.<nodeId>.1, 127.0.<nodeId>.2

        for (int i = nodeAccountStart; i < addressBookEntries + nodeAccountStart; i++) {
            // deprecated ip
            nodeAddressList.add(getNodeAddress(i, BASE_ACCOUNT_ID + i, String.format("127.0.%d.0", i), List.of()));

            // subset of only service endpoints
            nodeAddressList.add(getNodeAddress(i, BASE_ACCOUNT_ID + i, null, List.of(String.format("127.0.%d.0", i))));

            // another deprecated ip and more service endpoints
            nodeAddressList.add(getNodeAddress(
                    i,
                    BASE_ACCOUNT_ID + i,
                    String.format("127.0.%d.0", i),
                    List.of(String.format("127.0.%d.1", i), String.format("127.0.%d.2", i))));
        }

        NodeAddressBook.Builder nodeAddressBookBuilder =
                NodeAddressBook.newBuilder().addAllNodeAddress(nodeAddressList);

        byte[] addressBookBytes = nodeAddressBookBuilder.build().toByteArray();
        update(addressBookBytes, 2L, true);

        assertArrayEquals(addressBookBytes, addressBookService.getCurrent().getFileData());

        assertEquals(2, addressBookRepository.count()); // bootstrap and new address book with service endpoints
        assertEquals(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT + addressBookEntries, addressBookEntryRepository.count());
        assertEquals(addressBookEntries * numEndpointsPerNode, addressBookServiceEndpointRepository.count());
    }

    @Test
    void verifyAddressBookMigrationWithNewFileDataAfterCurrentAddressBook() {
        byte[] addressBookBytes1 = UPDATED.toByteArray();
        store(addressBookBytes1, 2L, false);

        byte[] addressBookBytes2 = UPDATED.toByteArray();
        store(addressBookBytes2, 3L, true);

        // initial migration
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(4L);
        assertAddressBook(addressBook, UPDATED);

        // valid file data added but no address book produced
        // file 101 update contents to be split over 1 update and 1 append operation
        byte[] addressBook101Bytes = FINAL.toByteArray();
        int index101 = addressBook101Bytes.length / 2;
        byte[] addressBook101Bytes1 = Arrays.copyOfRange(addressBook101Bytes, 0, index101);
        byte[] addressBook101Bytes2 = Arrays.copyOfRange(addressBook101Bytes, index101, addressBook101Bytes.length);
        fileDataRepository.save(createFileData(addressBook101Bytes1, 4L, false, TransactionType.FILEUPDATE));
        fileDataRepository.save(createFileData(addressBook101Bytes2, 5L, false, TransactionType.FILEAPPEND));

        // file 102 update contents to be split over 1 update and 1 append operation
        byte[] addressBook102Bytes = FINAL.toByteArray();
        int index = addressBook102Bytes.length / 2;
        byte[] addressBook102Bytes1 = Arrays.copyOfRange(addressBook102Bytes, 0, index);
        byte[] addressBook102Bytes2 = Arrays.copyOfRange(addressBook102Bytes, index, addressBook102Bytes.length);
        fileDataRepository.save(createFileData(addressBook102Bytes1, 6L, true, TransactionType.FILEUPDATE));
        fileDataRepository.save(createFileData(addressBook102Bytes2, 7L, true, TransactionType.FILEAPPEND));

        // migration on startup
        AddressBook newAddressBook = addressBookService.migrate();
        assertThat(newAddressBook.getStartConsensusTimestamp()).isEqualTo(8L);
        assertAddressBook(newAddressBook, FINAL);

        assertEquals(6, fileDataRepository.count());
        assertEquals(5, addressBookRepository.count()); // initial plus 4 files
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT
                        + (UPDATED.getNodeAddressCount() * 2L)
                        + (FINAL.getNodeAddressCount() * 2L),
                addressBookEntryRepository.count());
    }

    @Test
    @Transactional
    void verifyUpdateWithNewFileDataAfterCurrentAddressBook() {
        byte[] addressBookBytes1 = UPDATED.toByteArray();
        store(addressBookBytes1, 2L, false);

        byte[] addressBookBytes2 = UPDATED.toByteArray();
        store(addressBookBytes2, 3L, true);

        // initial migration
        AddressBook addressBook = addressBookService.getCurrent();
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(4L);
        assertAddressBook(addressBook, UPDATED);

        // valid file data added but no address book produced
        // file 101 update contents to be split over 1 update and 1 append operation
        byte[] addressBook101Bytes = FINAL.toByteArray();
        int index101 = addressBook101Bytes.length / 2;
        byte[] addressBook101Bytes1 = Arrays.copyOfRange(addressBook101Bytes, 0, index101);
        byte[] addressBook101Bytes2 = Arrays.copyOfRange(addressBook101Bytes, index101, addressBook101Bytes.length);
        fileDataRepository.save(createFileData(addressBook101Bytes1, 4L, false, TransactionType.FILEUPDATE));
        fileDataRepository.save(createFileData(addressBook101Bytes2, 5L, false, TransactionType.FILEAPPEND));

        // file 102 update contents to be split over 1 update and 1 append operation
        byte[] addressBook102Bytes = FINAL.toByteArray();
        int index = addressBook102Bytes.length / 2;
        byte[] addressBook102Bytes1 = Arrays.copyOfRange(addressBook102Bytes, 0, index);
        byte[] addressBook102Bytes2 = Arrays.copyOfRange(addressBook102Bytes, index, addressBook102Bytes.length);
        fileDataRepository.save(createFileData(addressBook102Bytes1, 6L, true, TransactionType.FILEUPDATE));
        fileDataRepository.save(createFileData(addressBook102Bytes2, 7L, true, TransactionType.FILEAPPEND));

        // migration on update, missing address books are created
        addressBookService.update(createFileData(addressBook101Bytes1, 10L, false, TransactionType.FILEUPDATE));
        AddressBook newAddressBook = addressBookService.getCurrent(); // latest missing address book is current
        assertThat(newAddressBook.getStartConsensusTimestamp()).isEqualTo(8L);
        assertAddressBook(newAddressBook, FINAL);

        assertEquals(7, fileDataRepository.count());
        assertEquals(5, addressBookRepository.count()); // initial plus 4 files
        assertEquals(
                TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT
                        + (UPDATED.getNodeAddressCount() * 2L)
                        + (FINAL.getNodeAddressCount() * 2L),
                addressBookEntryRepository.count());
    }

    @Test
    void getNode() {
        // given, when
        final var nodes = List.of(
                addressBookService.getNode(0L),
                addressBookService.getNode(1L),
                addressBookService.getNode(2L),
                addressBookService.getNode(3L));

        // then
        assertThat(nodes)
                .allMatch(c -> c.getStake() == 1L)
                .allMatch(c -> c.getTotalStake() == 4L)
                .allMatch(c -> c.getNodeAccountId().getNum() - 3 == c.getNodeId())
                .allSatisfy(c -> assertThat(c.getPublicKey()).isNotNull())
                .extracting(ConsensusNode::getNodeId)
                .containsExactly(0L, 1L, 2L, 3L);

        // when, then
        assertThat(addressBookService.getNode(4L)).isNull();
    }

    @Test
    void getNodesEmpty() {
        domainBuilder.addressBook().customize(ab -> ab.nodeCount(null)).persist();
        assertThatThrownBy(() -> addressBookService.getNodes())
                .isInstanceOf(InvalidDatasetException.class)
                .hasMessage("Unable to find a valid address book");
    }

    @Test
    void getNodesEmptyNodeStake() {
        assertThat(addressBookService.getNodes())
                .hasSize(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT)
                .allMatch(c -> c.getStake() == 1L)
                .allMatch(c -> c.getTotalStake() == 4L)
                .allMatch(c -> c.getNodeAccountId().getNum() - 3 == c.getNodeId())
                .allSatisfy(c -> assertThat(c.getPublicKey()).isNotNull())
                .extracting(ConsensusNode::getNodeId)
                .containsExactly(0L, 1L, 2L, 3L);
    }

    @CsvSource(textBlock = """
                            EQUAL, 10000, 1, 4
                            EQUAL, 0, 1, 4
                            STAKE, 10000, 10000, 40000
                            STAKE, 0, 1, 4
                            STAKE_IN_ADDRESS_BOOK, 10000, 10000, 40000
                            STAKE_IN_ADDRESS_BOOK, 0, 1, 4
                            """)
    @ParameterizedTest
    void getNodes(ConsensusMode mode, long stake, long expectedNodeStake, long expectedTotalStake) {
        long timestamp = domainBuilder.timestamp();
        var nodeId = new AtomicInteger(0);
        for (int i = 0; i < TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT; i++) {
            // node stake
            domainBuilder
                    .nodeStake()
                    .customize(n -> n.consensusTimestamp(timestamp)
                            .nodeId(nodeId.getAndIncrement())
                            .stake(stake))
                    .persist();
        }
        importerProperties.setConsensusMode(mode);

        assertThat(addressBookService.getNodes())
                .hasSize(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT)
                .allSatisfy(c -> assertThat(c).returns(expectedTotalStake, ConsensusNode::getTotalStake))
                .allSatisfy(c -> assertThat(c.getPublicKey()).isNotNull())
                .allMatch(c -> c.getStake() == expectedNodeStake)
                .extracting(ConsensusNode::getNodeId)
                .containsExactly(0L, 1L, 2L, 3L);
    }

    @CsvSource(textBlock = """
                            EQUAL, 1, 6
                            STAKE, 10000, 60000
                            STAKE_IN_ADDRESS_BOOK, 10000, 40000
                            """)
    @ParameterizedTest
    void getNodesWithNodeStakeCountMoreThanAddressBook(
            ConsensusMode mode, long expectedNodeStake, long expectedTotalStake) {
        long timestamp = domainBuilder.timestamp();
        var nodeId = new AtomicInteger(0);
        final int nodeCount = 6; // regardless of mode, always have 4 nodes in address book and 6 nodes in nodeStakes.
        for (int i = 0; i < nodeCount; i++) {
            // node stake
            domainBuilder
                    .nodeStake()
                    .customize(n -> n.consensusTimestamp(timestamp)
                            .nodeId(nodeId.getAndIncrement())
                            .stake(10000L))
                    .persist();
        }
        importerProperties.setConsensusMode(mode);

        assertThat(addressBookService.getNodes())
                .hasSize(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT)
                .allMatch(c -> c.getStake() == expectedNodeStake)
                .allMatch(c -> c.getTotalStake() == expectedTotalStake)
                .allMatch(c -> c.getNodeAccountId().getNum() - 3 == c.getNodeId())
                .allSatisfy(c -> assertThat(c.getPublicKey()).isNotNull())
                .extracting(ConsensusNode::getNodeId)
                .containsExactly(0L, 1L, 2L, 3L);
    }

    @Test
    void getNodesNegativeStake() {
        long timestamp = domainBuilder.timestamp();
        IntStream.range(0, 3)
                .forEach(i -> domainBuilder
                        .nodeStake()
                        .customize(
                                n -> n.consensusTimestamp(timestamp).nodeId(i).stake(-1L))
                        .persist());
        domainBuilder
                .nodeStake()
                .customize(n -> n.consensusTimestamp(timestamp).nodeId(3).stake(100L))
                .persist();
        assertThat(addressBookService.getNodes()).allMatch(c -> c.getTotalStake() == 100L);
    }

    @Test
    void getNodesOverflowStake() {
        long timestamp = domainBuilder.timestamp();
        IntStream.range(0, 4)
                .forEach(i -> domainBuilder
                        .nodeStake()
                        .customize(
                                n -> n.consensusTimestamp(timestamp).nodeId(i).stake(Long.MAX_VALUE))
                        .persist());
        assertThatThrownBy(() -> addressBookService.getNodes()).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void getNodesWithNodePublicKey() {
        // Every node has its own public key, so the configured key must replace all but one of them
        final var entries = addressBookService.getCurrent().getEntries();
        assertThat(entries).extracting(AddressBookEntry::getPublicKey).doesNotHaveDuplicates();
        final var publicKey = entries.iterator().next().getPublicKey();
        final var expected =
                AddressBookEntry.builder().publicKey(publicKey).build().getPublicKeyObject();
        importerProperties.setNodePublicKey(publicKey);

        try {
            assertThat(addressBookService.getNodes())
                    .hasSize(TEST_INITIAL_ADDRESS_BOOK_NODE_COUNT)
                    .extracting(ConsensusNode::getPublicKey)
                    .containsOnly(expected);
        } finally {
            importerProperties.setNodePublicKey(null);
        }
    }

    @Test
    void refresh() {
        long timestamp = domainBuilder.timestamp();
        domainBuilder
                .nodeStake()
                .customize(n -> n.consensusTimestamp(timestamp).nodeId(0))
                .persist();
        domainBuilder
                .nodeStake()
                .customize(n -> n.consensusTimestamp(timestamp).nodeId(1))
                .persist();
        domainBuilder
                .nodeStake()
                .customize(n -> n.consensusTimestamp(timestamp).nodeId(2))
                .persist();
        domainBuilder
                .nodeStake()
                .customize(n -> n.consensusTimestamp(timestamp).nodeId(3))
                .persist();

        // Verify cache is empty to start
        final var cache = cacheManager.getCache(CACHE_NAME);
        assertThat(cache.get(SimpleKey.EMPTY)).isNull();

        // getNode
        final var nodeIds = List.of(0L, 1L, 2L, 3L);
        assertThat(nodeIds.stream().map(cache::get)).containsOnlyNulls();

        // Verify getCurrent() adds an entry to the cache
        var nodes = addressBookService.getNodes();
        var nodesCache = cache.get(SimpleKey.EMPTY).get();
        assertThat(nodes)
                .isNotNull()
                .isEqualTo(nodesCache)
                .allMatch(node -> node.getStake() > 1)
                .allMatch(node -> node.getTotalStake() > 1)
                .allMatch(node -> node.getNodeAccountId() != null)
                .extracting(ConsensusNode::getNodeId)
                .containsExactlyElementsOf(nodeIds);

        // getNode
        final var nodeByIds = nodeIds.stream().map(addressBookService::getNode).toList();
        final var nodeByIdsCache = nodeIds.stream()
                .map(cache::get)
                .filter(Objects::nonNull)
                .map(Cache.ValueWrapper::get)
                .toList();
        assertThat(nodeByIds)
                .isNotNull()
                .isEqualTo(nodeByIdsCache)
                .allMatch(node -> node.getStake() > 1)
                .allMatch(node -> node.getTotalStake() > 1)
                .allMatch(node -> node.getNodeAccountId() != null)
                .extracting(ConsensusNode::getNodeId)
                .containsExactlyElementsOf(nodeIds);

        addressBookService.refresh();
        assertThat(cache.get(SimpleKey.EMPTY)).isNull();
        assertThat(nodeIds.stream().map(cache::get)).containsOnlyNulls();
    }

    @Test
    void startupSelectsTimestampedAddressBookWhenAtOrAfterStartDate() {
        // Given: a start date after T1
        importerProperties.setInitialAddressBook(null);
        importerProperties.setStartDate(instantFromNanos(T1 + 1));
        importerProperties.setNetwork("TESTNET");

        // When
        final var addressBook = addressBookService.getCurrent();

        // Then: fileData came from testnet-T1
        assertThat(addressBook.getFileData()).isEqualTo(initialAddressBookBytesT1);
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(1L);
        assertEquals(1, addressBookRepository.count());
    }

    @Test
    void startupFallsBackToPlainNetworkWhenNoTimestampedLessThanTarget() {
        // Given: a start date before T1 so no timestamped file qualifies
        importerProperties.setInitialAddressBook(null);
        importerProperties.setStartDate(instantFromNanos(T1 - 1));
        importerProperties.setNetwork("testnet");

        // When
        final var addressBook = addressBookService.getCurrent();

        // Then: falls back to plain 'addressbook/testnet'
        assertThat(addressBook.getFileData()).isEqualTo(initialAddressBookBytes);
        assertThat(addressBook.getStartConsensusTimestamp()).isEqualTo(1L);
        assertEquals(1, addressBookRepository.count());
    }

    @Test
    void startupFailsWhenNoPlainOrTimestampedResourceExists() {
        importerProperties.setInitialAddressBook(null);
        importerProperties.setNetwork("does-not-exist");
        importerProperties.setStartDate(instantFromNanos(T1));

        assertThatThrownBy(addressBookService::getCurrent)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to load bootstrap address book")
                .hasCauseInstanceOf(IOException.class);
    }

    @ExtendWith(OutputCaptureExtension.class)
    @Test
    @Transactional
    void updateKeepsEntryWithUnparsablePublicKey(CapturedOutput output) throws Exception {
        var validKey = HexFormat.of()
                .formatHex(KeyPairGenerator.getInstance("RSA")
                        .generateKeyPair()
                        .getPublic()
                        .getEncoded());
        var book = NodeAddressBook.newBuilder()
                .addNodeAddress(nodeAddress(0, 3, validKey))
                .addNodeAddress(nodeAddress(1, 4, "not-an-rsa-key"))
                .build();

        update(book.toByteArray(), 5L, true);

        var entries = addressBookService.getCurrent().getEntries();
        assertThat(entries)
                .filteredOn(entry -> entry.getNodeId() == 0L)
                .singleElement()
                .extracting(AddressBookEntry::getPublicKeyObject)
                .isNotNull();
        assertThat(entries)
                .filteredOn(entry -> entry.getNodeId() == 1L)
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.getPublicKey()).isEqualTo("not-an-rsa-key");
                    assertThat(entry.getPublicKeyObject()).isNull();
                });
        assertThat(output)
                .contains("Node 1 at consensus timestamp 6")
                .contains("public key that is missing or not supported");
    }

    @SuppressWarnings("deprecation")
    private NodeAddress nodeAddress(long nodeId, long accountNum, String publicKey) {
        var account = domainBuilder.entityNum(accountNum);
        return NodeAddress.newBuilder()
                .setMemo(ByteString.copyFromUtf8(account.toString()))
                .setNodeAccountId(account.toAccountID())
                .setNodeId(nodeId)
                .setRSAPubKey(publicKey)
                .build();
    }

    private ServiceEndpoint getServiceEndpoint(String ip, Integer port) throws UnknownHostException {
        return ServiceEndpoint.newBuilder()
                .setIpAddressV4(ByteString.copyFrom(InetAddress.getByName(ip).getAddress()))
                .setPort(port)
                .setDomainName("")
                .build();
    }

    @SuppressWarnings("deprecation")
    private NodeAddress earlyNodeAddress(int accountNum, String ip) {
        return NodeAddress.newBuilder()
                .setIpAddress(ByteString.copyFromUtf8(ip))
                .setNodeAccountId(domainBuilder.entityNum(accountNum).toAccountID())
                .setNodeId(0L)
                .setPortno(BASE_PORT)
                .build();
    }

    private NodeAddress getNodeAddress(
            int accountNum, String deprecatedMemo, String deprecatedIp, List<String> serviceEndpoints)
            throws UnknownHostException {
        NodeAddress.Builder nodeAddressBuilder = NodeAddress.newBuilder()
                .setDescription("NodeAddressWithServiceEndpoint")
                .setNodeAccountId(domainBuilder.entityNum(accountNum).toAccountID())
                .setNodeCertHash(ByteString.copyFromUtf8(accountNum + "NodeCertHash"))
                .setNodeId(accountNum - AddressBookServiceImpl.INITIAL_NODE_ID_ACCOUNT_ID_OFFSET)
                .setRSAPubKey(accountNum + "RSAPubKey")
                .setStake(500);

        if (StringUtils.isNotBlank(deprecatedIp)) {
            nodeAddressBuilder
                    .setIpAddress(ByteString.copyFromUtf8(deprecatedIp))
                    .setPortno(BASE_PORT);
        }

        if (StringUtils.isNotBlank(deprecatedMemo)) {
            nodeAddressBuilder.setMemo(ByteString.copyFromUtf8(deprecatedMemo));
        }

        for (String endpoint : serviceEndpoints) {
            nodeAddressBuilder.addServiceEndpoint(getServiceEndpoint(endpoint, BASE_PORT));
        }

        return nodeAddressBuilder.build();
    }

    private void assertAddressBookData(byte[] expected, long consensusTimestamp) {
        AddressBook actualAddressBook =
                addressBookRepository.findById(consensusTimestamp).get();
        assertArrayEquals(expected, actualAddressBook.getFileData());
    }

    @SuppressWarnings("deprecation")
    private void assertAddressBook(AddressBook actual, NodeAddressBook expected) {
        var listAssert = assertThat(actual.getEntries()).hasSize(expected.getNodeAddressCount());

        for (NodeAddress nodeAddress : expected.getNodeAddressList()) {
            listAssert.anySatisfy(abe -> {
                assertThat(abe.getMemo()).isEqualTo(nodeAddress.getMemo().toStringUtf8());
                assertThat(abe.getNodeAccountId()).isEqualTo(EntityId.of(nodeAddress.getNodeAccountId()));
                assertThat(abe.getNodeCertHash())
                        .isEqualTo(nodeAddress.getNodeCertHash().toByteArray());
                assertThat(abe.getPublicKey()).isEqualTo(nodeAddress.getRSAPubKey());
                assertThat(abe.getNodeId()).isEqualTo(nodeAddress.getNodeId());

                assertAddressBookEndPoints(abe, nodeAddress);
            });
        }
    }

    // The service creates an endpoint from the deprecated IP address and port, plus one for every service endpoint
    @SuppressWarnings("deprecation")
    private void assertAddressBookEndPoints(AddressBookEntry actual, NodeAddress nodeAddress) {
        final var expected = new HashSet<AddressBookServiceEndpoint>();
        final var ipAddress = nodeAddress.getIpAddress().toStringUtf8();
        if (!ipAddress.isBlank()) {
            expected.add(serviceEndpoint(actual, "", ipAddress, nodeAddress.getPortno()));
        }

        for (final var serviceEndpoint : nodeAddress.getServiceEndpointList()) {
            expected.add(serviceEndpoint(
                    actual,
                    serviceEndpoint.getDomainName(),
                    ipAddressV4(serviceEndpoint.getIpAddressV4()),
                    serviceEndpoint.getPort()));
        }

        assertThat(actual.getServiceEndpoints()).containsExactlyInAnyOrderElementsOf(expected);
    }

    private static String ipAddressV4(ByteString ipAddress) {
        if (ipAddress.size() != 4) {
            return "";
        }

        try {
            return InetAddress.getByAddress(ipAddress.toByteArray()).getHostAddress();
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    private static AddressBookServiceEndpoint serviceEndpoint(
            AddressBookEntry entry, String domainName, String ipAddress, int port) {
        return AddressBookServiceEndpoint.builder()
                .consensusTimestamp(entry.getConsensusTimestamp())
                .domainName(domainName)
                .ipAddressV4(ipAddress)
                .nodeId(entry.getNodeId())
                .port(port)
                .build();
    }
}
