# Notes on operating Apache Jena Fuseki and TDB

Unless otherwise noted, "TDB" means "[Apache Jena TDB2](https://jena.apache.org/documentation/tdb2/)", 
and not TDB1, although several items of TDB1 documentation apply to TDB2.

For use in Smart Cache Graph, there is an additional label store for each database with RDF
ABAC and also a GraphQL service.

## Hardware

TDB uses memory mapped files for database indexes. These are cached by the
operating system in the filing system cache, not in the JVM heap.  Memory mapped
files form part of the Java process's virtual memory space. The Java process can
therefore appear to be very large but that does not mean the actual physical
process size is large.

The database design benefits from local SSD.

Databases that greatly exceed the size of the machine RAM wil be slow if the
disk is a HDD and/or remote storage.

## Configuration

There are no configuration parameters except some [fine-tuning
parameters](https://jena.apache.org/documentation/tdb/store-parameters.html)
useful only for small scale deployments,. Otherwise TDB

## Heap

A Fuseki server supports multiple databases.  Each database operates
independently; they do not share resources.

Each database uses heap space for query execution and also for caching the RDF
terms in the database. Each database needs about 1.5Gbytes (the "about" is
because the size of caches entries - especially literals can vary between
usage).

The cache is an LRU cache. It fills up over time so it does not hit its maximum
size until after the server has been operating for a while.  A setting for
maximum heap size `-Xmx` of 2 gigabytes per database is a good starting point.

## Backup

On the CORE platform, a database can be rebuilt by starting a new instance and
having it load all events from the knowledge topic.

It is possible to separately have a data backup taken remotely by simply making
an HTTP request:

`GET https://server:3030/database`

assuming that there is an endpoint:

```
:someService rdf:type fuseki:Service ;
    fuseki:name "/database" ;
    fuseki:endpoint [ fuseki:operation fuseki:gsp-r ; ] ;
    ...
```
Note - this must not be accessible outside the CORE platform because it does not implement RDF-ABAC filtering.


The request will stream the data in the database.  The request can specific the content-type.

## Compaction

A Fuseki-TDB database does not reclaim unused automatically which would need
tracking data in-use while transactions were in progress.  A similar situation
happens in PostgreSQL, which provides the "vacuum" operation.

The database can grow quite large. It should be compacted from time-to-time.

Due to this problem, we have an additional module, `Initial Compaction`, has been added
which will call the compact operation after the HTTP server has started. This is automatically
turned on but can be disabled by setting the
environment variable `DISABLE_INITIAL_COMPACTION`.

Compaction endpoints are exposed by Smart Cache Graph:
- `POST /$/compact/<dataset>` for compaction of a single dataset
- `POST /$/compactall` for compaction of all configured datasets

These can execute on a live server. While maintenance operations such as compaction, backup, or
restore are in progress, dataset-backed requests are rejected with HTTP `503 Service Unavailable`
before they attempt to open a transaction. Health check and other control endpoints such as
`/$/ping` remain available during maintenance.

Before a restore takes its rollback point backup, it briefly claims each dataset in the backup to check that
the dataset can be restored. This pre-restore check rejects no requests, but other maintenance, such as
compaction, can't start on the dataset while it runs.

### Restore storage generations

TDB2 restores bulk-load the backup's gzipped N-Quads into a fresh directory beside the live
storage generation. The live store is never cleared. Jena's synchronous bulk loader defers secondary
index construction while ensuring index-write failures propagate to the restore thread; a failed load
cannot publish a partially indexed generation. Loading cost therefore depends on the backup,
without deleting the live store's quads or retaining copy-on-write deletion pages.

After loading finishes, restore uses the same exclusive switch window as RO Compaction. It
restores the registered modules (including Kafka offsets and security labels), publishes the new
`Data-NNNN` generation only if they all succeed, then closes and deletes the old generation. If the
old generation can't be fully deleted, the restore still succeeds: a warning names the directory, which
TDB2 no longer selects and which can be removed while the server is stopped. The restored generation
keeps the dataset's existing prefixes, as the old in-place restore did, because backups (N-Quads) carry
none.

If Graph can't record a restore's outcome in its `.restore-status` marker, for example because the disk
is unavailable, that dataset's result reports failure and says why, and the other datasets in the
request are still restored. Graph errs towards withholding: a restore that went on to change data
stays withheld, even if the restored data is already live, until a successful restore.
If a generation is renamed but cannot be opened, the dataset remains quarantined. A retry uses a
number above every existing generation, preserving the failed publication and ensuring the
successful retry is selected on restart, without requiring a restart before retrying.
Kafka ingest remains paused and dataset requests receive HTTP `503` throughout the restore.
Non-TDB2 datasets, and in-memory TDB2 datasets (`--mem--`), retain the transactional restore path.
On that path a failed module doesn't stop the restore, as before. The exception is a module that failed
after starting irreversible work, such as resetting some Kafka connectors' offsets and not others, on a
dataset Graph keeps a restore marker for: a TDB2 dataset, in-memory ones included. Then nothing more is
replaced, the restore fails, and the dataset is withheld until a successful retry. A dataset that isn't
TDB2 at all has no restore marker, so nothing records partial work: its restore carries on past such a
failure and can still report success, as it did before.

A failed load discards its temporary directory and leaves the live stores unchanged. A process
killed during loading also leaves the original generation selected on restart. Its `restore-load-*`
directory is never selected by TDB2, and Graph deletes it at the next start-up, before the dataset is
served, logging each one it removes. A directory that can't be deleted is logged and left for the next
start-up; it can also be removed by hand while the server is stopped. Don't delete the `.restore-status`
file beside them: it is the restore marker that withholds a dataset after an interrupted restore.
Once restore starts replacing labels or publishing the generation, the durable restore marker
covers interruption: an incomplete restore withholds the dataset until a successful retry.

Kafka restore validates all connector state files before resetting any offsets. It also requires each
connector to be running: Fuseki Kafka can only reset a running connector's offsets, so a connector with
no running driver fails the restore before any offsets are reset, and the old data keeps serving.
Restore also checks that each source has initialized through an unpaused poll. A source
paused before its first poll is rejected without changing any offsets or quarantining an otherwise
consistent dataset. The failed restore resumes ingest, allowing initialization; retry once ingest
has started. A dataset already quarantined keeps its pause and quarantine.
Immediately before resets begin, it records that irreversible work has started. If a reset then fails, the dataset stays
quarantined, the old generation is retained, and ingest stays paused. RO Compaction of a withheld
dataset is still allowed, for example to free space for the retry, but leaves its ingest paused. A successful restore retry
resets all offsets, publishes the restored generation, removes quarantine, and resumes ingest.
The public retry precheck preserves an existing quarantine pause through disk checks and the
rollback point backup; an aborted or timed-out retry cannot resume that ingest.

Kafka resets are acknowledged by the source's polling thread before the new generation can be
published. A late failure, interruption, or timeout keeps the old generation quarantined and ingest
paused. `KAFKA_RESTORE_RESET_TIMEOUT` sets the positive ISO-8601 timeout (default `PT30S`). The
pinned Kafka libraries expose no public completion API, so a compatibility bridge checks their
reset state; if that state is incompatible after a library upgrade, restore refuses before requesting
any offsets. Enqueueing shares the polling thread's reset lock, preventing acknowledgement of a
partially enqueued request. The bridge's tests drive the real Kafka source's reset logic, but stand in for its
read policy and Kafka consumer.

A reset only moves the Kafka consumer, while a connector that syncs from its state file restarts from
the offsets saved there. So once every reset has been applied, restore also saves the backup's offsets
to each connector's offset store and writes its state file. A restart before the first post-restore
commit then resumes from the backup's offsets, not the newer pre-restore ones. For each restored
partition, it also removes offsets saved under any other consumer group: restoring a backup takes the
highest offset for a partition across every group in the state file, so a leftover higher offset from
an earlier group would otherwise override this rewind the next time that backup is restored. If the offsets can't be
saved, the Kafka module fails after its resets, so the dataset stays withheld with ingest paused until a
successful retry. A restore also needs each connector's source to have an offset store; Fuseki Kafka
always provides one. The offsets committed to the Kafka consumer group itself are not changed.

Restore markers are written to a temporary file, flushed, atomically replaced, and their directory
synced before irreversible work starts. A failed write propagates and preserves the previous record.
Failure-finalization keeps quarantine in memory even if disk remains unavailable. Unreadable or
malformed markers also withhold the dataset on restart; they are never treated as missing markers.
The marker filesystem must support atomic replacement and directory syncing.

Restore checks usable disk space before taking its rollback point backup, on the filesystem
containing the TDB2 container and on the one containing the backup directory, then checks the
TDB2 container's filesystem again immediately before loading the new generation. If
space is insufficient or cannot be measured, the restore reports failure without changing the live
stores or writing an incomplete-restore marker. A failure at the first check takes no rollback
point; the second check accounts for space consumed by that backup or earlier dataset restores.
Non-TDB2 restores are exempt.

The estimate allows the larger of the current live generation's file sizes and **200 MiB plus
2 times the uncompressed N-Quads size**, adds the labels backup's file sizes, then adds **10%**
headroom for bulk indexing and other working space. The live generation is a floor, not a cap:
a backup larger than the live data raises the estimate. Existing store and backup files already
consume disk space, so their occupied space is not subtracted from free space again.

The first check also allows for the rollback point backup. That backup holds each dataset's live
data as gzipped N-Quads, plus its labels. It is estimated from the backup being restored: that
backup's compressed size and labels file sizes are both scaled up by the live quad count divided by
the backup's quad count, with neither scaled below its original size. This counts both data and
labels ingested since the backup. If the backup has no quads, the RDF allowance is 64 bytes per live
quad; if it has labels files, their existing size plus 128 bytes per live quad is allowed instead of
multiplying their fixed empty-store overhead by the live quad count. The rollback point is
then zipped beside its files, and the zip may be encrypted beside that, so the peak is **2 times** the
estimate (**3 times** with encryption and `BACKUP_DELETE_GENERATED_FILES=false`), plus **10%**
headroom. That peak must fit on the backup directory's filesystem. When the backup directory is on
the same filesystem as the TDB2 container, it is also added to the dataset's own requirement, since
the rollback point is written there first and kept.

The gzip stream is read once, without writing an expanded copy, to measure its complete
uncompressed size (including concatenated gzip members and backups over 4 GiB) and count its
quads. Each dataset's live quads are counted in a read transaction, which doesn't block ingest.
Both add a pass over the data before restore, but cost less than the rollback point backup
itself; the restore estimate is reused for the second check.

| Setting | Default | Meaning |
| --- | --- | --- |
| `RESTORE_DISK_SPACE_CHECK` | `true` | Set explicitly to `false` to bypass both checks |
| `RESTORE_DISK_SPACE_FACTOR` | `2.0` | Estimated generation bytes per byte of uncompressed N-Quads, plus the 200 MiB base; must be finite and at least 1 |

Invalid settings reject the restore. The estimate is deliberately conservative and can be tuned
for the dataset's observed storage ratio. It is not a space reservation or a guaranteed upper
bound; other processes can consume disk after a check. The checks cover the TDB2 container's
filesystem and the backup directory's; labels placed on another filesystem need their own
capacity. Non-TDB2 datasets in the same restore aren't included in the rollback point estimate.

### RO Compaction

RO means read-only: queries remain available while the compacted copy is built, and writes and
Kafka ingest are paused. During the switch to the new copy, dataset requests receive HTTP `503`
instead of waiting for a transaction.

Compactions requested through these endpoints use *RO Compaction (read-only compaction)* by default: the dataset keeps answering
queries while the copy is built, and writes are rejected (HTTP `503`). A RO Compaction:

1. Pauses Kafka ingest into the dataset, waiting for each connector to commit its open batch.
   Connectors configured against the dataset (`/knowledge`) or one of its endpoints
   (`/knowledge/upload`) are both found. If ingest doesn't pause in time the compaction is skipped
   (`SKIPPED_LOCK_CONTENTION`).
2. Waits for any other in-progress write transactions to finish, and skips if they don't.
3. Copies the live data to a new `Data-NNNN` directory. Queries continue against the current copy.
4. Enters the switching phase and rejects new dataset requests with HTTP `503` and a
   `Retry-After: 1` header, as switching normally takes moments. (Other maintenance rejections,
   e.g. writes during the copy or a restore, have no `Retry-After`, as they can last much longer.)
   It waits for
   requests already accepted by the filter to finish, including those that have not started
   their transaction yet, before taking the exclusive lock and switching copies. This prevents
   waiting queries from filling Jetty's request threads and blocking health checks. If requests
   or transactions do not finish within the switch timeout, the new copy is discarded, the
   database is left unchanged and the result is `SKIPPED_LOCK_CONTENTION`. Read access is
   restored after switching, a timeout or an exception.
5. Deletes the old copy and resumes Kafka ingest.

Distribution graph deletions wait for an RO Compaction to finish rather than running during it.

Free disk space is checked first. The compacted copy is written alongside the current one, so the
compaction is skipped (`SKIPPED_INSUFFICIENT_DISK_SPACE`) unless there is room for it, plus 10%
headroom. The compacted size is estimated as follows:

- Most of a bloated store is old copies of index blocks, but TDB2's node data file
  (`nodes-data.obj`) is append-only, so it grows with the live data, not with the garbage.
- So the estimate is the last compacted size, scaled up by how much the node data has grown since.
  The node data size after each compaction is recorded in `.last-compaction-nodes`, next to
  `.last-compaction`.
- If there's no usable last compaction, the estimate is the size of an empty store (about 200 MB)
  plus `COMPACTION_NODE_DATA_RATIO` (default 20) bytes per byte of node data. That's the case when
  there was no previous compaction, or it was of a store with very little data (under 64 MB of node
  data), e.g. the compaction at startup of a new, empty store.
  - A compacted store of default graph data is around 10 times its node data. Quads in named graphs
    take more index space, so the default allows twice that.
  - For example, a store that has grown to 60 GB from about 4 GB of live data, with 431 MB of node
    data, is estimated at about 8.8 GB. Falling back to the current size instead would ask for
    66 GB, refusing to compact the stores that most need it.
- If the node data size can't be found, the estimate is the current size, which is the most the copy
  can need.
- The estimate is never more than the current size.

Each check logs its estimate, what it was based on, and the free space available.

Long-running compactions log their progress every minute, and log a warning if the new copy has
stopped growing.

Compaction at startup always runs with exclusive access, as nothing else is running yet.

| Environment variable | Default | Purpose |
|---|---|---|
| `COMPACTION_RO` | `true` | Set to `false` for the previous behaviour: requested compactions need exclusive access (no active transactions at all), so they are skipped while queries are running, and every request gets `503` while they run |
| `COMPACTION_INGEST_PAUSE_TIMEOUT` | `PT2M` | How long to wait for Kafka ingest to pause |
| `COMPACTION_WRITER_DRAIN_TIMEOUT` | `PT1M` | How long to wait for other write transactions to finish |
| `COMPACTION_SWITCH_TIMEOUT` | `PT1M` | How long to wait for accepted requests and in-flight transactions to finish before switching. New dataset requests receive `503` during this phase |
| `COMPACTION_PROGRESS_LOG_INTERVAL` | `PT1M` | How often a running compaction logs its progress |
| `COMPACTION_DISK_SPACE_CHECK` | `true` | Set to `false` to skip the free disk space check |
| `COMPACTION_NODE_DATA_RATIO` | `20` | Bytes of compacted store per byte of node data, used by the free disk space check when there's no usable previous compaction to scale from |

Durations are ISO-8601.

> [!NOTE]
> RO Compaction doesn't use Jena's `DatabaseMgr.compact`. Jena's compaction switches over
> while queries are running, and a query that spans the switch leaves the compaction waiting
> forever (apache/jena#3488).

Successful responses from both endpoints return JSON:
```json
{
  "status": "ok",
  "datasets": {
    "/knowledge": "COMPACTED"
  }
}
```

Possible per-dataset outcomes are:
- `COMPACTED`
- `SKIPPED_ALREADY_COMPACTED`
- `SKIPPED_PREVIOUSLY_COMPACTED`
- `SKIPPED_LOCK_CONTENTION` (the dataset couldn't be compacted safely right now, e.g. ingest didn't pause, or queries
  didn't finish in time for the switch-over; try again later)
- `SKIPPED_MAINTENANCE_IN_PROGRESS` (a compaction, backup, restore or pre-restore check of the dataset is already
  running)
- `SKIPPED_INSUFFICIENT_DISK_SPACE` (not enough free space for the compacted copy)
- `SKIPPED_NOT_TDB2`

When compaction throws an exception, the endpoint returns HTTP `500` with an
error message that includes dataset information.

## Backup / Restore

In order to improve the resiliency of the Smart Cache Graph the facility to back up the data is currently being worked upon. 
At present only the underlying Fuseki-TDB will be saved. This will be extended to include backing up the security label, and Kafka offsets too.
An obvious follow-up will be the ability to restore from backup.

This facility can be turned on by setting the environment variable `ENABLE_BACKUPS` to true.

### Encryption
It is also possible to encrypt backup files using [PGP](https://en.wikipedia.org/wiki/Pretty_Good_Privacy) for more secure storage or transportation. In order to do this you need to provide a PGP key pair and passphrase using the following enviroment variables:
- `BACKUPS_PRIVATE_KEY_URL` - the URL of the private key file, for example `file:///tmp/private.asc`
- `BACKUPS_PUBLIC_KEY_URL` - the URL of the public key file, for example `file:///tmp/public.asc`
- `BACKUPS_PASSKEY` - the passphrase used when creating the key

If these environment variables are not set, or one of them is missing, encryption will not be applied. A warning message is shown in the application log files if encryption is not enabled.

If you need to create a PGP key pair this can be done as follows:
```shell
gpg --full-generate-key
``` 
Select the default or other appropriate options and choose a passphrase - this will need to be set as the value of the `BACKUPS_PASSKEY` environment variable. Then list the public keys:
```shell
gpg --list-keys --keyid-format=long
```
> [!CAUTION]
> Care must be taken not to loose the passphrase as this will render existing backups unreadable and replacement keys will need to be created for future backups.

Copy the key ID for the public key you just created, e.g. `F2C0B93297F09448`, then export the key to a file:
```shell
gpg --armor --export F2C0B93297F09448 > public.asc
```
Do the same for the private key, first obtaining the private key ID: 
```shell
gpg --list-secret-keys --keyid-format=long
```
Then write this to a file as well:
```shell
gpg --armor --export-secret-keys F2C0B93297F09448 > private.asc
```
## Exclusions

There is an additional Fuseki module `JWT Servlet Auth` that applies authentication to all the endpoints offered by the server.

We have disabled authentication for a number of the utility endpoints listed below:
- `/$/ping`
- `/$/metrics` 
- `/$/stats`

At present, they are hard-coded.  As mentioned above, though, the compact operation can disable write operations during the compaction process and be accessible by non-authorised users. 
Users need to be aware of this when deploying with the `--compact` command line setting. We recommend disabling remote access to this via other means.
