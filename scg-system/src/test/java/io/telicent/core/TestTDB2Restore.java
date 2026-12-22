/*
 *  Copyright (c) Telicent Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.telicent.core;

import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.sys.StoreConnection;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.tdb2.TDBException;
import org.apache.jena.tdb2.loader.DataLoader;
import org.apache.jena.tdb2.loader.LoaderFactory;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.stubbing.Answer;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class TestTDB2Restore {
    @TempDir Path directory;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String DATA = """
            <urn:new> <urn:p> <urn:o> .
            _:same <urn:p> <urn:o> <urn:g> .
            _:same <urn:q> <urn:o> .
            """;

    private DatasetGraphSwitchable dataset;
    private boolean seeded;

    private AutoCloseable dataset() {
        dataset = (DatasetGraphSwitchable) DatabaseMgr.connectDatasetGraph(directory.toString());
        if (seeded) {
            return dataset::close;
        }
        Txn.executeWrite(dataset, () -> dataset.getDefaultGraph().add(NodeFactory.createURI("urn:old"),
                NodeFactory.createURI("urn:p"), NodeFactory.createURI("urn:o")));
        seeded = true;
        return dataset::close;
    }

    private TDB2Restore prepare(DatasetGraphSwitchable dataset) throws Exception {
        return TDB2Restore.prepare(dataset, stream -> RDFParser.fromString(DATA, Lang.NQUADS).parse(stream));
    }

    private List<String> directories() throws Exception {
        try (var files = Files.list(directory)) {
            return files.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void bulkLoadIsInvisibleUntilOtherStoresAreComplete() throws Exception {
        try (var ignored = dataset()) {
            var old = dataset.get();
            try (var prepared = prepare(dataset)) {
                assertSame(old, dataset.get());
                assertTrue(prepared.publish(TIMEOUT, () -> {
                    assertSame(old, dataset.get(), "Labels and offsets restore before the data switches");
                    return true;
                }, () -> assertSame(old, dataset.get())));
            }
            assertNotSame(old, dataset.get());
            assertEquals(List.of("Data-0002"), directories());
            Txn.executeRead(dataset, () -> {
                assertFalse(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null));
                assertEquals(2, dataset.getDefaultGraph().size());
                var named = dataset.getGraph(NodeFactory.createURI("urn:g")).find().next();
                assertTrue(dataset.getDefaultGraph().contains(named.getSubject(), NodeFactory.createURI("urn:q"), null));
            });
            Txn.executeWrite(dataset, () -> dataset.getDefaultGraph().add(NodeFactory.createURI("urn:after"),
                    NodeFactory.createURI("urn:p"), NodeFactory.createURI("urn:o")));
        }
        try (var ignored = dataset()) {
            assertTrue(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath().contains("Data-0002"));
            assertEquals(3, Txn.calculateRead(dataset, () -> dataset.getDefaultGraph().size()));
        }
    }

    @Test
    void failedLoadIsDiscardedAndRetryUsesAFreshStore() throws Exception {
        try (var ignored = dataset()) {
            var old = dataset.get();
            long workerCount = loaderWorkerCount();
            assertThrows(IllegalStateException.class, () -> TDB2Restore.prepare(dataset, stream -> {
                // Simulate failure before RIOT sends stream.finish().
                stream.start();
                stream.triple(org.apache.jena.graph.Triple.create(NodeFactory.createURI("urn:partial"),
                        NodeFactory.createURI("urn:p"), NodeFactory.createURI("urn:o")));
                throw new IllegalStateException("load failed");
            }));
            assertEquals(workerCount, loaderWorkerCount(), "Failed loads must drain their indexer workers");
            assertSame(old, dataset.get());
            assertEquals(List.of("Data-0001"), directories());
            try (var retry = prepare(dataset)) {
                assertTrue(retry.publish(TIMEOUT, () -> true, () -> {}));
            }
            assertEquals(List.of("Data-0002"), directories());
        }
    }

    private static long loaderWorkerCount() {
        return Thread.getAllStackTraces().values().stream().filter(stack ->
                java.util.Arrays.stream(stack).anyMatch(frame ->
                        frame.getClassName().startsWith("org.apache.jena.tdb2.loader.main."))).count();
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "false, 1", "true, 0", "true, 4"})
    void indexWriteFailureKeepsTheLiveGenerationAndAllowsRetry(boolean named, int index) throws Exception {
        try (var ignored = dataset()) {
            var old = dataset.get();
            // Inject at the actual tuple index, so this exercises errors originating inside Jena's loader,
            // including primary and secondary indexes for both triples and named quads.
            try (var factories = mockStatic(LoaderFactory.class, CALLS_REAL_METHODS)) {
                Answer<DataLoader> failIndex = call -> {
                    DatasetGraphTDB target = call.getArgument(0);
                    var table = (named ? target.getQuadTable() : target.getTripleTable())
                            .getNodeTupleTable().getTupleTable();
                    TupleIndex failing = spy(table.getIndex(index));
                    doThrow(new TDBException("injected index write failure")).when(failing).add(any());
                    table.setTupleIndex(index, failing);
                    return (DataLoader) call.callRealMethod();
                };
                // Cover the former phased implementation as well, so the test demonstrates the regression.
                factories.when(() -> LoaderFactory.phasedLoader(any(), any())).thenAnswer(failIndex);
                factories.when(() -> LoaderFactory.sequentialLoader(any(), any())).thenAnswer(failIndex);
                assertThrows(TDBException.class, () -> prepare(dataset));
            }
            assertSame(old, dataset.get());
            assertEquals(1, Txn.calculateRead(dataset, () -> dataset.getDefaultGraph().size()));
            assertEquals(List.of("Data-0001"), directories(), "The failed generation must be discarded");
            try (var retry = prepare(dataset)) {
                assertTrue(retry.publish(TIMEOUT, () -> true, () -> {}));
            }
            assertEquals(List.of("Data-0002"), directories());
        }
    }

    @Test
    void failedLabelsNeverPublishTheNewGeneration() throws Exception {
        try (var ignored = dataset()) {
            var old = dataset.get();
            try (var prepared = prepare(dataset)) {
                assertFalse(prepared.publish(TIMEOUT, () -> false, () -> fail("Must not publish")));
            }
            assertSame(old, dataset.get());
            assertEquals(List.of("Data-0001"), directories());
        }
    }

    @Test
    void temporaryDirectoryCannotBeConfusedWithTheRestoreMarker() throws Exception {
        assertFalse(RestoreMarkerStore.MARKER_FILE.startsWith(TDB2Restore.TEMPORARY_PREFIX),
                "Removing abandoned loads by prefix must never remove the restore marker");
        try (var ignored = dataset()) {
            try (var prepared = prepare(dataset)) {
                assertEquals(1, directories().stream().filter(name -> name.startsWith(TDB2Restore.TEMPORARY_PREFIX))
                                             .count(), directories().toString());
            }
            assertEquals(List.of("Data-0001"), directories());
        }
    }

    @Test
    void discardAbandonedDeletesOnlyRestoreLoadDirectories(@TempDir Path outside) throws Exception {
        try (var ignored = dataset()) {
            Path abandoned = Files.createDirectories(directory.resolve(TDB2Restore.TEMPORARY_PREFIX + "killed/sub"));
            Files.writeString(abandoned.resolve("nodes.dat"), "partial");
            Path notADirectory = Files.writeString(directory.resolve(TDB2Restore.TEMPORARY_PREFIX + "file"), "x");
            Path marker = Files.writeString(directory.resolve(RestoreMarkerStore.MARKER_FILE), "{}");
            Path target = Files.writeString(outside.resolve("keep.txt"), "keep");
            Path link = directory.resolve(TDB2Restore.TEMPORARY_PREFIX + "link");
            Files.createSymbolicLink(link, outside);
            Files.createSymbolicLink(abandoned.resolve("inner-link"), outside);

            assertEquals(1, TDB2Restore.discardAbandoned(dataset, "/test"));

            assertFalse(Files.exists(directory.resolve(TDB2Restore.TEMPORARY_PREFIX + "killed")));
            assertTrue(Files.exists(notADirectory), "Only directories are restore loads");
            assertTrue(Files.isSymbolicLink(link), "Links are never followed or deleted");
            assertTrue(Files.exists(target), "Nothing outside the container is touched");
            assertTrue(Files.exists(marker), "The restore marker must survive");
            assertEquals(List.of("Data-0001"), directories().stream()
                    .filter(name -> !name.startsWith(TDB2Restore.TEMPORARY_PREFIX)).toList());
            assertEquals(1, Txn.calculateRead(dataset, () -> dataset.getDefaultGraph().size()));
        }
    }

    @Test
    void discardAbandonedIgnoresDatasetsWithoutAContainer() {
        assertEquals(0, TDB2Restore.discardAbandoned(null, "/none"));
        assertEquals(0, TDB2Restore.discardAbandoned(
                (DatasetGraphSwitchable) DatabaseMgr.createDatasetGraph(), "/memory"));
    }

    @Test
    void publishedGenerationHasTheSamePermissionsAsTheOneItReplaces() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        try (var ignored = dataset()) {
            var before = Files.getPosixFilePermissions(directory.resolve("Data-0001"));
            try (var prepared = prepare(dataset)) {
                assertTrue(prepared.publish(TIMEOUT, () -> true, () -> {}));
            }
            assertEquals(before, Files.getPosixFilePermissions(directory.resolve("Data-0002")),
                         "Must follow the umask like TDB2's own generations, not be owner-only");
        }
    }

    @Test
    void onlyOnDiskTdb2DatasetsAreRestoredIntoAFreshGeneration() throws Exception {
        assertFalse(TDB2Restore.supports(null));
        var memory = (DatasetGraphSwitchable) DatabaseMgr.createDatasetGraph();
        assertFalse(TDB2Restore.supports(memory));
        assertThrows(java.io.IOException.class, () -> prepare(memory));
        try (var ignored = dataset()) {
            assertTrue(TDB2Restore.supports(dataset));
        }
    }

    @Test
    void abandonedTemporaryGenerationIsNotSelectedAfterRestart() throws Exception {
        try (var ignored = dataset()) {
            Files.createDirectory(directory.resolve(TDB2Restore.TEMPORARY_PREFIX + "interrupted"));
            try (var prepared = prepare(dataset)) {
                // Closing without publication models an abandoned restore; the stray directory models SIGKILL.
            }
        }
        try (var ignored = dataset()) {
            assertTrue(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath().contains("Data-0001"));
            assertEquals(1, Txn.calculateRead(dataset, () -> dataset.getDefaultGraph().size()));
        }
    }

    @Test
    void readerFinishesBeforeSwitchAndTimeoutLeavesOldStoreIntact() throws Exception {
        try (var ignored = dataset(); var executor = Executors.newSingleThreadExecutor()) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            var reader = executor.submit(() -> Txn.calculateRead(dataset, () -> {
                started.countDown();
                try {
                    assertTrue(finish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    throw new RuntimeException(ex);
                }
                return dataset.getDefaultGraph().size();
            }));
            assertTrue(started.await(10, TimeUnit.SECONDS));
            try {
                try (var prepared = prepare(dataset)) {
                    assertThrows(RuntimeException.class,
                            () -> prepared.publish(Duration.ofMillis(20), () -> fail("Reader still active"), () -> {}));
                }
            } finally {
                finish.countDown();
            }
            assertEquals(1, reader.get(10, TimeUnit.SECONDS));
            assertEquals(List.of("Data-0001"), directories());
            try (var prepared = prepare(dataset)) {
                assertTrue(prepared.publish(TIMEOUT, () -> true, () -> {}));
            }
        }
    }

    @Test
    void renamedGenerationThatFailsToOpenDoesNotBlockRetry() throws Exception {
        try (var ignored = dataset()) {
            var old = dataset.get();
            try (var prepared = prepare(dataset)) {
                try (var connections = mockStatic(StoreConnection.class, CALLS_REAL_METHODS)) {
                    connections.when(() -> StoreConnection.connectCreate(any(Location.class)))
                               .thenThrow(new TDBException("transient reopen failure"));
                    assertThrows(TDBException.class, () -> prepared.publish(TIMEOUT, () -> true, () -> {}));
                }
            }
            assertSame(old, dataset.get());
            assertEquals(List.of("Data-0001", "Data-0002"), directories());
            Txn.executeRead(dataset, () ->
                    assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null)));
            try (var retry = TDB2Restore.prepare(dataset, stream -> RDFParser.fromString(
                    "<urn:retry> <urn:p> <urn:o> .\n", Lang.NQUADS).parse(stream))) {
                assertTrue(retry.publish(TIMEOUT, () -> true, () -> {}));
            }
            assertEquals(List.of("Data-0002", "Data-0003"), directories(),
                         "Keep the failed publication intact, but supersede it with the successful retry");
            assertNotSame(old, dataset.get());
        }
        try (var ignored = dataset()) {
            assertEquals(directory.resolve("Data-0003").toRealPath(),
                         Path.of(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath()));
            Txn.executeRead(dataset, () -> {
                assertEquals(1, dataset.getDefaultGraph().size());
                assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:retry"), null, null));
            });
        }
    }

    @Test
    void retryPublishesAboveEveryExistingGenerationEvenWithGaps() throws Exception {
        try (var ignored = dataset()) {
            Path reserved = Files.createDirectory(directory.resolve("Data-0004"));
            Path sentinel = Files.writeString(reserved.resolve("keep"), "do not overwrite an earlier publication");
            try (var prepared = prepare(dataset)) {
                assertTrue(prepared.publish(TIMEOUT, () -> true, () -> {}));
            }
            assertEquals(List.of("Data-0004", "Data-0005"), directories());
            assertEquals("do not overwrite an earlier publication", Files.readString(sentinel));
            assertEquals(directory.resolve("Data-0005").toRealPath(),
                         Path.of(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath()));
        }
    }
}
