# Memory Improvements — June 2026

A review of the memory-related work in June 2026, focused on **Smart Cache Search** and **Smart Cache Graph** — and the shared libraries underneath.

---

## TL;DR

The driver was repeated Out-Of-Memory (OOM) crashes of both SC Search and SC Graph in both the SI & QA test environments. 
A coordinated investigation reduced and bounded memory usage across the stack and made it observable.

Each app needed different fixes:

- **Smart Cache Search** — the wins were mostly about *releasing server-side and in-flight resources*: clearing Elasticsearch context-scroll sessions properly (CORE-1318, building on CORE-1101), cancelling in-flight requests that had already failed or timed out (CORE-1338), and capping native allocator fragmentation with `MALLOC_ARENA_MAX=2`.
- **Smart Cache Graph** — the picture was more myriad. The headline fix was **correcting leaking RocksDB read/write options**, alongside a set of related transaction-processing and snapshot fixes in RocksDB, sensible default JVM memory options, and the same `MALLOC_ARENA_MAX=2` lever.

Underneath both apps, the shared libraries (`smart-cache-storage`, `rdf-abac`, `smart-caches-core`) gained the actual RocksDB memory caps, leak fixes and observability that the apps inherit.

![Theme map](images/memory-improvements/01_theme_map.png)

Most of this work is tracked under JIRA tickets **CORE-1318**, **CORE-1338**, **CORE-1101**, **CORE-1350**, **CORE-1147** and **CORE-1310**.

---

## Why this work happened

The crashes were intermittent and grew worse as datasets grew, which pointed at memory that was accumulating rather than a single bad allocation. 
A large part of the difficulty was that the worst offenders were *native* (off-heap) memory, not the JVM heap. 
The graph and label stores are backed by RocksDB, a C++ library used from Java via JNI, so most of its memory lives **outside** the JVM heap and never appears in heap dumps or standard JVM metrics. 
The first problem, therefore, was that we couldn't even *measure* where the memory was going. 
That is why the work pairs **bounding memory** (caps, leak fixes, cancelling/releasing work) with **observability** (metrics and periodic reporting): as you can't manage what you can't see.

---

## Smart Cache Search — what fixed it

Search's memory and stability problems were dominated by **resources that were never released** — both on the Elasticsearch side and within in-flight request handling.

**1. Context-scroll clearing (CORE-1318, building on CORE-1101).**
Search uses Elasticsearch *scroll* contexts to page through large result sets. 
Each open scroll holds server-side resources until it is explicitly cleared, and these were lingering.
Previous work to optimise request processing by off-loading the clearing of scrolls, CORE-1101, actually caused performance degradation under concurrency.
The fix (CORE-1318) collects the scroll IDs used by a query and clears them once scrolling completes, reverting to a synchronous clean-up by default** and tightened the concurrency handling (checking state before synchronising, rather than serialising every request). 
This was the single most impactful change for Search.

**2. `MALLOC_ARENA_MAX=2` (native allocator fragmentation).**
glibc's allocator creates many memory "arenas" (roughly CPU × 8 — e.g. 32 on a typical QA node), and these hold on to freed memory, inflating apparent RSS and pushing the container towards its limit. 
Running with `MALLOC_ARENA_MAX=2` caps that fragmentation/retention.

**3. Default JVM memory options (CORE-1120 / CORE-1147).**
The Search Helm charts now ship far more sensible JVM defaults (heap as a percentage of container memory, controlled heap give-back, and ceilings on previously-unbounded metaspace/code-cache regions) so that JVM doesn't over-commit inside the container.

**4. Cancelling failed / timed-out in-flight requests (CORE-1338).**
Requests that exceeded their timeout were leaving work running in the background. CORE-1338 cancels these in-flight requests when a query exceeds its timeout, so that failed requests stop consuming memory and resources instead of running to completion unnoticed.
Another related issue was that in order to calculate whether a request had timed out, we waited for the initial request to return. That meant a timed out request could take a full minute to return before we could calculate that the threshold of, say, 15 seconds had passed.

---

## Smart Cache Graph — what fixed it

For Graph the cause was more myriad, and centred on RocksDB (which backs the security label store via `rdf-abac`). The fixes live mostly in the shared `smart-cache-storage` / `rdf-abac` libraries that Graph consumes.

**1. Leaking RocksDB read/write options (the main fix).**
RocksDB `ReadOptions` / `WriteOptions` objects were being allocated per transaction and **never freed**, leaking native memory on *every* single read and write. Over a long-running graph service this steadily climbed until the container OOM'd. 
The fix introduces shared, reused options with proper cleanup (`ShortLivedTransactionContext`, `NestedTransactionContext`) so these native objects are released.

**2. Related transaction-processing and snapshot fixes.**
Several connected RocksDB issues were addressed alongside the read/write options leak:

- **Read-only operations no longer take a snapshot** and no longer allocate a full transaction. A new `ReadOnlyTransactionContext` *"performs direct RocksDB reads without allocating a transaction"* — no transaction object, no write options.
- Label-store transactions are now **read/write aware**, so read paths take the cheap route (CORE-1350, in `rdf-abac`).
- `LabelStore.remove()` was implemented for RocksDB so deletions actually release storage rather than leaving orphaned entries (CORE-1310).
- A proper **`LabelStore.remove()`** plus safe-guarded delete transactions, and closing `DBOptions` / `ColumnFamilyOptions` (and the block cache / bloom filter) via try-with-resources, including across a `restore()`.

**3. RocksDB memory is now bounded.**
The RocksDB defaults were changed so native memory has a ceiling rather than growing with the dataset. This is what stops the slow climb that led to OOM.

![RocksDB memory before vs after](images/memory-improvements/02_rocksdb_memory.png)

**4. JVM defaults, `MALLOC_ARENA_MAX`, and observability.**
Graph ships default JVM memory options (CORE-1147), defaults `MALLOC_ARENA_MAX=2` in its container image (CORE-1318), and gained a disk-usage metric for TDB2 datasets plus a new `FMod_MemoryInfo` module that periodically reports memory to the logs (CORE-1147).

![Process memory layout and the new levers](images/memory-improvements/03_process_memory.png)

---

## Measured impact — SI (improved) vs QA (older)

The charts below compare a Smart Cache Graph instance running the **improved build in SI** against an **older instance in QA**, over a comparable day. 
These are opportunistic snapshots rather than a controlled benchmark (see the caveats), but the difference is stark.

**Container memory (working set).** The clearest result. 
The older QA instance climbs steadily to the **10 GiB container limit**, hits it around 13:30, and drops sharply — the signature of an OOM/restart — before recovering to a sustained ~7 GiB. The improved SI instance peaks at **3.24 GiB during initial ingest** and then settles to a flat **~1 GiB** for the rest of the day.

<table>
<tr><th>QA — older build</th><th>SI — improved build</th></tr>
<tr>
<td><img src="images/qa_stats.png" alt="QA container CPU/memory" /></td>
<td><img src="images/si_stats.png" alt="SI container CPU/memory" /></td>
</tr>
</table>

**JVM heap & total.** The older build sustains ~2–2.5 GiB of heap with heavy GC sawtooth throughout the day. 
The improved build drains its heap back to near-zero once ingest is done, with JVM total settling to ~256 MiB and non-heap roughly halving (~256 MiB → ~128 MiB) thanks to the metaspace/code-cache ceilings.

<table>
<tr><th>QA — older build</th><th>SI — improved build</th></tr>
<tr>
<td><img src="images/qa_jvm.png" alt="QA JVM heap/total/non-heap" /></td>
<td><img src="images/si_jvm.png" alt="SI JVM heap/total/non-heap" /></td>
</tr>
</table>

**What stands out:** the improved instance did **more** work for **less** memory — it consumed ~700k Kafka records versus ~350k on the older instance, yet idled at ~1 GiB working set instead of climbing into the multi-GiB range and hitting the limit. Crucially, the steady upward climb that ends in an OOM on the older build is gone; the improved build returns memory after ingest and holds flat.

> **Caveats (this is illustrative, not a benchmark).** The two instances were not perfectly matched: ingest volumes differ (~700k vs ~350k records), the time windows and workloads aren't identical, and resource settings differ (QA: request 10 GiB / CPU 1.5; SI: request 8 GiB / CPU 1). Treat these as supporting evidence of the direction and magnitude of the improvement rather than precise figures.

---

## The shared foundation

The bulk of the RocksDB memory work lives in `smart-cache-storage` (with `rdf-abac` consuming it and `smart-caches-core` providing reporting).

**Bounding RocksDB native memory.** 
A RocksDB database is an LSM-tree; its native memory is roughly memtables + block cache + **table-reader memory** (the index/filter blocks of every *open* SST file) + iterators + misc. 
The table-reader term was the problem: `maxOpenFiles` defaulted to `-1`, so RocksDB kept every SST file open and pinned its index/filter blocks indefinitely, growing without limit as data grew. 
The new defaults:

- **`maxOpenFiles` capped at 1024** — bounds pinned table-reader memory.
- A **single shared 256 MB LRU block cache** across all column families — one bounded ceiling.
- **`cache_index_and_filter_blocks` enabled** so index/filter blocks live inside (and are bounded by) the shared cache rather than unbounded table-reader memory; marked high-priority so they're evicted last, with L0 blocks pinned.

A subtle bug fix went with this: these settings *must* be applied via `ColumnFamilyOptions` to take effect — they were previously set in a way that silently never applied. This fix was applied with an accompanying guide to the configuration - `docs/rocksdb-configuration-reference.md`.

**Native leak fixes.** Beyond the read/write options leak above, `openInternal()`/`closeInternal()` now track and free the configured block cache and bloom filter, and `DBOptions`/`ColumnFamilyOptions` are released via try-with-resources (including across `restore()`).

**Default JVM memory options (CORE-1147).** Instead of letting the JVM guess, the charts now set:

```
-XX:InitialRAMPercentage=20 -XX:MaxRAMPercentage=40   (graph; 80 for search)
-XX:MinHeapFreeRatio=20 -XX:MaxHeapFreeRatio=40 -XX:-ShrinkHeapInSteps
-XX:InitialCodeCacheSize=8m -XX:ReservedCodeCacheSize=64m
-XX:MetaspaceSize=32m -XX:MaxMetaspaceSize=256m
-XX:MaxDirectMemorySize=100m
```

These bound the heap relative to container memory, control how aggressively the heap gives memory back, and cap previously-unbounded regions (metaspace, code cache, direct memory).

> **Update (October 2026):** for Graph, the 100 MB direct memory cap must be paired with `JETTY_OUTPUT_BUFFER_SIZE`
> (the chart now sets it to 64 KiB). Without it, Graph spends a large share of its time in `System.gc()` full
> collections under query load. See [Direct memory and the Jetty output buffer](#direct-memory-and-the-jetty-output-buffer).
>
> **Update (December 2026):** this applies to Fuseki-based Graph only. The native Graph runtime does not use Jetty, so
> `JETTY_OUTPUT_BUFFER_SIZE` has gone; the 100 MB cap stays, with plenty of headroom (see the end of the section below).

**Observability (CORE-1147).** RocksDB now exposes OpenTelemetry metrics (memory gauges, transaction counters including active transactions, internal stats), and `smart-caches-core` reports **Max/Total/Free** memory separately and **periodically logs memory every 5 minutes** (configurable via `MEMORY_INFO_INTERVAL` / `--memory-info-interval`). Disk-usage metrics were added for RocksDB and TDB2.

> Note: a "Kafka memory" change was explored in `smart-caches-core` (stashed `KafkaEventSource` work) but was not merged in this window as the results were somewhat inconclusive in the limited testing afforded to a dev laptop.

---

## Direct memory and the Jetty output buffer

*Added October 2026 (CORE-1576).*

Capping direct memory at 100 MB exposed a second source of churn in Graph. Fuseki configures Jetty with a **5 MiB
response output buffer**, but Jetty's default buffer pool only reuses buffers of up to **64 KiB**. So every HTTP
response allocates a brand-new 5 MiB direct buffer, which is only freed when the garbage collector runs. Profiling
attributed 97% of Graph's native allocation bytes to this path; Kafka, RocksDB and TDB2 were negligible.

What happens depends on the cap:

- **No cap:** direct memory grows by gigabytes between collections until the container is OOM-killed.
- **With `-XX:MaxDirectMemorySize`:** each time the cap is reached the JDK calls `System.gc()`, a stop-the-world full
  collection. With the chart's 100 MB cap that is roughly every 20 responses, so the rate rises with query traffic.

Measured on a Raspberry Pi 5 with the chart's JVM settings, under a read burst:

| | Default (5 MiB buffer) | `JETTY_OUTPUT_BUFFER_SIZE=32768` |
|---|---|---|
| Full GCs in an hour | 8,434 | 0 |
| Time paused in GC | 28% | 0.4% |
| Burst throughput | 104 queries/s | 1,573 queries/s |
| Burst p50 / p99 latency | 105 / 219 ms | 4 / 15 ms |

Nothing errors and memory looks healthy, so the problem shows up only as latency and lost throughput.

**Fix:** set `JETTY_OUTPUT_BUFFER_SIZE` (bytes) so the buffer is pooled. The Helm chart defaults
`java.jettyOutputBufferSize` to `65536`, the largest size Jetty pools. Responses larger than the buffer start streaming
once it fills, so an error after that point can only truncate the response rather than change its status code.

**Spotting it:** the Graph telemetry dashboard's *JVM Memory, GC & Storage* row shows full GCs per hour, time paused
in GC and direct buffer memory. A steady stream of `G1 Old Generation` collections, or direct memory repeatedly climbing
to the cap, means the buffer size isn't set. `-XX:+ExplicitGCInvokesConcurrent` removes the stop-the-world pauses but
costs around a quarter of peak throughput, so treat it as a stop-gap only.

**Native Graph runtime (December 2026).** Without Fuseki, Graph serves HTTP with Grizzly, which writes responses
through heap buffers, so this source of churn is gone and `JETTY_OUTPUT_BUFFER_SIZE` with it. Measured on a Mac with
the chart's JVM settings (2 GB heap, `-XX:MaxDirectMemorySize=100m`), 16 clients for 65 s mixing full-dataset SELECTs
(300,000 rows), CONSTRUCTs and Graph Store dumps: direct memory peaked at 10.1 MB, with no `System.gc()` collections
under load and no direct memory errors. The 100 MB cap is kept as a bound with about tenfold headroom.

---

## Net effect

Both applications moved from *"native memory can grow and leak without limit, and we can't see it"* to *"every major memory region has a configured ceiling, the leaks and lingering resources that eroded those ceilings are closed, and actual usage is reported via metrics and logs."*

For **Search**, releasing scroll contexts and cancelling failed in-flight work removed the steady resource build-up that triggered OOMs. For **Graph**, fixing the leaking read/write options and bounding RocksDB's native memory removed the slow climb that led to the same outcome. In both cases the new metrics and periodic memory reporting mean future regressions should be caught early rather than discovered as a crash in production.
