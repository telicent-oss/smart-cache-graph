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

import org.apache.jena.atlas.io.IO;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.riot.system.StreamRDFWrapper;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.TDBException;
import org.apache.jena.system.progress.MonitorOutputs;
import org.apache.jena.tdb2.loader.DataLoader;
import org.apache.jena.tdb2.loader.LoaderFactory;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;
import org.apache.jena.tdb2.store.tupletable.TupleTable;
import org.apache.jena.tdb2.sys.StoreConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * A restore prepared off-line, invisible to TDB2's generation discovery until publication.
 * The caller must hold the dataset's maintenance claim and pause ingest throughout this object's lifetime.
 */
public final class TDB2Restore implements AutoCloseable {
    /**
     * Name prefix of the directory a restore loads into before publishing it as {@code Data-NNNN}
     * <p>
     * Deliberately unlike the restore marker file ({@link RestoreMarkerStore#MARKER_FILE}, {@code .restore-status})
     * in the same directory: an operator removing abandoned loads with {@code rm -rf restore-load-*} must never
     * delete the marker, which would release a dataset that an interrupted restore had withheld.
     * </p>
     */
    public static final String TEMPORARY_PREFIX = "restore-load-";
    private static final Logger LOG = LoggerFactory.getLogger(TDB2Restore.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final DatasetGraphSwitchable container;
    private final DatasetGraphTDB current;
    private final Path temporary;
    private final Path destination;
    private boolean published;

    private static final Pattern GENERATION = Pattern.compile("Data-(\\d+)");
    private static final int CREATE_ATTEMPTS = 100;

    private TDB2Restore(DatasetGraphSwitchable container) throws IOException {
        if (!supports(container)) {
            throw new IOException("Not an on-disk TDB2 dataset; it cannot be restored into a fresh generation");
        }
        this.container = container;
        this.current = (DatasetGraphTDB) container.get();
        Path old = Path.of(current.getLocation().getDirectoryPath());
        Matcher generation = GENERATION.matcher(old.getFileName().toString());
        if (!generation.matches()) {
            throw new IOException("Live storage is not a Data-NNNN generation: " + old);
        }
        destination = nextGeneration(old);
        // A crashed load must never look like a selectable Data-NNNN generation at startup.
        temporary = createLoadDirectory(container.getContainerPath());
    }

    /**
     * A previous publication may have renamed its store but failed before switching the live container. Preserve
     * that directory, and publish above every existing generation so startup selects a successful retry too.
     */
    private static Path nextGeneration(Path current) throws IOException {
        try {
            int highest = Integer.parseInt(current.getFileName().toString().substring("Data-".length()));
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(current.getParent(), "Data-*")) {
                for (Path entry : entries) {
                    Matcher generation = GENERATION.matcher(entry.getFileName().toString());
                    if (generation.matches()) {
                        highest = Math.max(highest, Integer.parseInt(generation.group(1)));
                    }
                }
            }
            return current.resolveSibling(String.format("Data-%04d", Math.incrementExact(highest)));
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new IOException("No supported restore generation follows those in " + current.getParent(), ex);
        }
    }

    /**
     * Whether a dataset can be restored into a fresh generation: it is TDB2 stored on disk in a container directory.
     * Anything else, an in-memory TDB2 dataset ({@code --mem--}) included, keeps the transactional restore.
     *
     * @param container Dataset's switchable container, may be {@code null}
     */
    public static boolean supports(DatasetGraphSwitchable container) {
        return container != null
                && container.getContainerPath() != null
                && container.get() instanceof DatasetGraphTDB tdb
                && !tdb.getLocation().isMem()
                && tdb.getLocation().getDirectoryPath() != null;
    }

    /**
     * Creates the load directory with the same default permissions as any other directory (the process umask), as
     * TDB2 and RO Compaction do. It is renamed into place as the live generation, so it must not be owner-only, which
     * {@link Files#createTempDirectory} would make it on POSIX file systems.
     */
    private static Path createLoadDirectory(Path containerPath) throws IOException {
        for (int attempt = 0; attempt < CREATE_ATTEMPTS; attempt++) {
            Path candidate = containerPath.resolve(TEMPORARY_PREFIX + Long.toUnsignedString(RANDOM.nextLong()));
            try {
                return Files.createDirectory(candidate);
            } catch (FileAlreadyExistsException ex) {
                // Vanishingly unlikely; try another name
            }
        }
        throw new IOException("Unable to create a restore load directory in " + containerPath);
    }

    /**
     * Deletes load directories left in a dataset's container by restores that never finished, such as one whose
     * process was killed part way through loading
     * <p>
     * Call only at start-up, before the dataset is served or any restore can begin: a restore in progress has its
     * own load directory here. Such a directory is never selected by TDB2, so deleting it changes nothing the dataset
     * serves; it only gives back the disk space, which a later restore's free-space check would otherwise count as
     * used. Only real directories named with {@link #TEMPORARY_PREFIX} are removed; symbolic links are neither
     * followed nor deleted, and the restore marker ({@code .restore-status}) is never touched. A directory that
     * cannot be deleted is logged and left for the next start-up, never failing start-up itself.
     * </p>
     *
     * @param container   Dataset's switchable container, may be {@code null} if it is not managed as TDB2
     * @param datasetName Dataset name, for logging
     * @return How many abandoned load directories were deleted
     */
    public static int discardAbandoned(DatasetGraphSwitchable container, String datasetName) {
        Path containerPath = container == null ? null : container.getContainerPath();
        if (containerPath == null || !Files.isDirectory(containerPath)) {
            return 0;
        }
        int deleted = 0;
        try (DirectoryStream<Path> loads = Files.newDirectoryStream(containerPath, TEMPORARY_PREFIX + "*")) {
            for (Path load : loads) {
                if (!Files.isDirectory(load, LinkOption.NOFOLLOW_LINKS)) {
                    LOG.warn("[RESTORE] Leaving {} in place: it is named like an abandoned restore load for {} but "
                                     + "is not a directory", load, datasetName);
                    continue;
                }
                try {
                    deleteTree(load);
                    deleted++;
                    LOG.info("[RESTORE] Deleted abandoned restore load {} for dataset {}", load, datasetName);
                } catch (IOException | RuntimeException ex) {
                    LOG.warn("[RESTORE] Unable to delete abandoned restore load {} for dataset {}: {}", load,
                             datasetName, ex.getMessage());
                }
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[RESTORE] Unable to look for abandoned restore loads for dataset {} in {}: {}", datasetName,
                     containerPath, ex.getMessage());
        }
        return deleted;
    }

    /** Deletes a directory tree without following symbolic links: a link inside is deleted, not its target. */
    private static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Bulk-loads a new store without modifying the live generation, which is only read to copy its prefixes.
     */
    public static TDB2Restore prepare(DatasetGraphSwitchable container, Consumer<StreamRDF> parse) throws IOException {
        TDB2Restore restore = new TDB2Restore(container);
        boolean loaded = false;
        try {
            restore.load(parse);
            loaded = true;
            return restore;
        } finally {
            if (!loaded) {
                // Whatever stopped the load, including an Error, discard its partial generation
                restore.discardAfterFailedLoad();
            }
        }
    }

    private void load(Consumer<StreamRDF> parse) {
        Location location = Location.create(temporary);
        try {
            ROCompaction.copyConfigFiles(current.getLocation(), location);
            DatasetGraphTDB target = StoreConnection.connectCreate(location).getDatasetGraphTDB();
            bulkLoad(target, parse);
            copyPrefixes(container, target);
        } finally {
            StoreConnection.internalExpel(location, true);
        }
    }

    /**
     * Jena's phased loader logs indexer-thread failures without propagating them to finishBulk(). The sequential bulk
     * loader also defers secondary indexes, but performs every write on this thread, so failures abort this isolated
     * generation instead of publishing incomplete data (or stalling a pipe).
     */
    private static void bulkLoad(DatasetGraphTDB target, Consumer<StreamRDF> parse) {
        DataLoader loader = LoaderFactory.sequentialLoader(target, MonitorOutputs.nullOutput());
        TupleTable triples = target.getTripleTable().getNodeTupleTable().getTupleTable();
        TupleTable quads = target.getQuadTable().getNodeTupleTable().getTupleTable();
        TupleIndex[] tripleIndexes = triples.getIndexes().clone();
        TupleIndex[] quadIndexes = quads.getIndexes().clone();
        RuntimeException failure = null;
        boolean finished = false;
        try {
            loader.startBulk();
            parse.accept(new DefaultGraphAsTriples(loader.streamRDF()));
            loader.finishBulk();
            finished = true;
        } catch (RuntimeException ex) {
            failure = ex;
            throw ex;
        } finally {
            if (!finished) {
                abortLoad(target, loader, failure);
            }
            // The loader detaches secondary indexes while parsing. On failure it doesn't reattach them, but
            // closing/uncaching the failed store must close those indexes too before its files are deleted.
            restoreIndexes(triples, tripleIndexes);
            restoreIndexes(quads, quadIndexes);
        }
    }

    /** Ends a failed load's write transaction; the generation it was writing is discarded either way */
    private static void abortLoad(DatasetGraphTDB target, DataLoader loader, RuntimeException failure) {
        if (!target.isInTransaction()) {
            return;
        }
        try {
            loader.finishException(failure != null ? failure : new TDBException("Restore load did not complete"));
        } catch (RuntimeException cleanup) {
            if (failure != null) {
                failure.addSuppressed(cleanup);
            } else {
                LOG.warn("[RESTORE] Could not end a failed restore load cleanly: {}", cleanup.getMessage());
            }
        }
    }

    /** Discards a load that failed, without hiding why it failed */
    private void discardAfterFailedLoad() {
        try {
            close();
        } catch (RuntimeException cleanup) {
            LOG.warn("[RESTORE] Could not discard the failed restore load {}: {}", temporary, cleanup.getMessage(),
                     cleanup);
        }
    }

    /** N-Quads emits default-graph statements as quads; the sequential loader requires triples. */
    private static final class DefaultGraphAsTriples extends StreamRDFWrapper {
        DefaultGraphAsTriples(StreamRDF destination) {
            super(destination);
        }

        @Override
        public void quad(Quad quad) {
            if (quad.isDefaultGraph() || quad.isTriple()) {
                triple(quad.asTriple());
            } else {
                super.quad(quad);
            }
        }
    }

    /**
     * Copies the live dataset's prefixes into the restored generation. Backups are N-Quads, which carry no prefixes,
     * and the old in-place restore (clear, then parse) kept them, so a restore must not lose them. Only reads the live
     * dataset; its prefixes can't change before publication, because a restore rejects dataset requests and pauses
     * ingest throughout.
     */
    static void copyPrefixes(DatasetGraphSwitchable live, DatasetGraphTDB target) {
        Map<String, String> prefixes = Txn.calculateRead(live, () -> new LinkedHashMap<>(live.prefixes().getMapping()));
        if (!prefixes.isEmpty()) {
            Txn.executeWrite(target, () -> target.prefixes().putAll(prefixes));
        }
    }

    private static void restoreIndexes(TupleTable table, TupleIndex[] indexes) {
        for (int i = 0; i < indexes.length; i++) {
            table.setTupleIndex(i, indexes[i]);
        }
    }

    /**
     * Drains transactions using compaction's switch window, restores the other stores, then publishes the copy.
     * The caller must durably mark irreversible work before doing it, including before publication.
     * Returns false when another module failed; the old generation remains selected.
     */
    public boolean publish(Duration timeout, BooleanSupplier restoreModules, Runnable beforePublication) {
        boolean exclusive = ROCompaction.runExclusively(container, timeout, () -> {
            if (container.get() != current) {
                throw new TDBException("The live generation changed while preparing a restore");
            }
            if (!restoreModules.getAsBoolean()) {
                return;
            }
            beforePublication.run();
            try {
                Files.move(temporary, destination);
            } catch (IOException ex) {
                throw new TDBException("Unable to publish restore generation " + destination, ex);
            }
            Location location = Location.create(destination);
            DatasetGraphTDB replacement = StoreConnection.connectCreate(location).getDatasetGraphTDB();
            ROCompaction.switchTo(container, current, replacement);
            published = true;
        });
        if (!exclusive) {
            throw new TDBException("Timed out waiting for exclusive restore access after " + timeout);
        }
        if (published) {
            Path old = Path.of(current.getLocation().getDirectoryPath());
            try {
                ROCompaction.retire(current, old, true, timeout);
            } catch (RuntimeException ex) {
                // The restore has already succeeded: the new generation is live and is the one TDB2 selects on
                // restart. Failing here would withhold a correctly restored dataset just to report leftover files.
                LOG.warn("[RESTORE] Restored generation {} is live, but the old generation {} could not be fully "
                                 + "deleted and is using disk space; remove it while the server is stopped: {}",
                         destination, old, ex.getMessage(), ex);
            }
        }
        return published;
    }

    @Override
    public void close() {
        StoreConnection.internalExpel(Location.create(temporary), true);
        if (Files.exists(temporary)) {
            IO.deleteAll(temporary);
        }
        // Once renamed, the durable restore marker covers crash recovery. Do not remove a generation that
        // startup could already have selected, or one to which the switch partially succeeded.
    }
}
