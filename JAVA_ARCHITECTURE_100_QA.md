# Java LSM Lab: Architecture and Performance Notes — 100 Questions

This guide describes the Java 21 backend currently in `lsm engine/src/main/java/com/lsmlab/Main.java`, its React dashboard, and its AWS deployment. It separates the LSM concepts the project demonstrates from the parts the current implementation actually executes. That distinction matters: several settings and policy choices are present in the UI but are not yet wired into storage behavior.

## 1. Project shape and Java choices

### 1. What does this project do?
It is a single-process key/value storage service built around an LSM-tree style write path. A React/Vite dashboard calls its JSON API to inspect data, issue reads and writes, run synthetic workloads, view metrics, and request compaction or recovery.

### 2. Why use an LSM tree for this project?
An LSM tree makes writes sequential and append-oriented: record a change in the WAL and memory first, then write sorted immutable files later. This is useful for learning write amplification, read amplification, caching, Bloom filters, flushes, and compaction in one system.

### 3. What is the service entry point?
`com.lsmlab.Main.main` reads `LSM_PORT`, `LSM_BIND_ADDRESS`, and `LSM_DATA_DIR`, constructs the engine, starts the JDK `HttpServer`, and installs a shutdown hook.

### 4. Why use Java 21?
Java 21 is an LTS release with modern language and runtime support. This project uses the standard JDK HTTP server, records, NIO file channels, concurrent collections, and executors without requiring a large framework for a small standalone API.

### 5. What Java libraries are used?
Jackson Databind parses request JSON and serializes responses. AWS SDK for Java 2.x provides S3 access and credential discovery. Other storage, HTTP, scheduling, and concurrency pieces use the JDK.

### 6. Why is Maven used?
`pom.xml` pins the compiler release to Java 21, declares Jackson and AWS SDK dependencies, and uses Maven Shade to package dependencies into `target/lsm-engine.jar`.

### 7. What does the Docker build do?
The first image stage uses Maven with Temurin 21 to build the jar. The runtime stage uses a Java 21 JRE, runs as UID 10001, and starts the jar with container-aware heap sizing and exit-on-out-of-memory behavior.

### 8. Why is the AWS credential provider chain useful?
`DefaultCredentialsProvider` checks standard AWS credential sources. In EC2, this lets the app use its instance role and temporary credentials without embedding long-lived access keys in the image.

### 9. How is the HTTP service concurrent?
The JDK server dispatches requests through a fixed-size executor. Storage state is held in concurrent or lock-protected structures. The executor has a fixed number of worker threads; its work queue is not explicitly bounded by this code.

### 10. What does the shutdown hook clean up?
It stops the background simulation, asks the HTTP server to stop, and closes the S3 client. Persistent files remain in the configured data directory or mounted volume.

## 2. Write path, MemTable, and WAL

### 11. What happens on PUT?
The engine takes its lock, increments the global sequence, appends a PUT record to the WAL, forces the WAL channel, inserts the latest record into the sorted MemTable, invalidates that key's cache entry, updates counters, and checks the MemTable byte threshold for a flush.

### 12. What is a MemTable?
It is the mutable in-memory map of the newest record for each key. Here it is a `ConcurrentSkipListMap<String, Record>`, so keys are maintained in sorted order and the latest PUT or DELETE replaces the previous in-memory version.

### 13. Why use a skip-list map?
A skip list gives expected logarithmic lookup and update while keeping keys ordered. Ordered keys simplify sorted flush output and range-oriented inspection. The JDK implementation handles its own concurrent map operations.

### 14. Is the Java MemTable a hand-built skip list?
No. It uses the JDK's `ConcurrentSkipListMap`. The dashboard reports a skip-list shape, but displayed node heights are generated from key hashes for visualization; they are not the internal JDK node heights.

### 15. What is a record?
A record stores a value, a tombstone/deleted flag, and a monotonically increasing sequence number. The fields are final, so a record instance is immutable after construction.

### 16. Why does each record have a sequence number?
If a key appears in several files, the sequence identifies which version is newest. Compaction keeps the record with the greatest sequence for each key.

### 17. What is the WAL?
The write-ahead log is an append-only binary file named `wal.log`. It records the sequence, operation, key length, value length, and UTF-8 key/value bytes before the write is placed in memory.

### 18. Why write the WAL before the MemTable?
If the process exits after a durable WAL append but before a later flush, startup can replay the operation. This is the write-ahead rule: the durable recovery record precedes the in-memory mutation.

### 19. How does the WAL force data to storage?
Each append writes through a `FileChannel` and calls `force(true)`. That asks the operating system to flush file content and metadata. It increases durability but adds synchronous write latency.

### 20. What happens when a WAL record is incomplete?
Replay checks the record header and declared payload lengths. If the final record is short, it truncates the file back to the start of that record. Invalid magic or unreasonable lengths are treated as corruption and throw an error.

### 21. Is the WAL checksummed?
No. The current format has a magic value and lengths but no per-record checksum. A torn tail is detected by length; arbitrary bit corruption inside a complete record is not reliably detected.

### 22. Can the Java engine replay the former C++ WAL?
The Java code reads and writes the same little-endian field order used by the previous C++ WAL format. This supports replay of compatible WAL records that still exist in the local data volume.

### 23. What is a tombstone?
A tombstone is a DELETE record with a sequence number. It says the key is deleted, but it must remain visible to reads until older SSTable versions are reconciled, or an older value could incorrectly reappear.

### 24. How is a DELETE handled?
It appends a DEL record to the WAL, stores a tombstone in the MemTable, removes any cached value for that key, increments the write counter, and may trigger the same size-based flush as a PUT.

### 25. What ends the WAL's active tail?
A successful MemTable flush publishes the new table and manifest, then truncates and forces the WAL. A crash before truncation can cause old records to replay; sequence-aware reads and compaction are intended to reconcile versions.

## 3. Flush, SSTables, and compaction

### 26. What is a flush?
A flush takes the sorted MemTable snapshot and writes it as a new immutable SSTable. It publishes the file, uploads it when S3 is enabled, updates the manifest, clears the MemTable, and truncates the WAL.

### 27. Why are SSTables immutable?
Immutable files avoid in-place update coordination. A new write creates a newer record in memory and later another file; compaction merges files in the background or when requested.

### 28. What does an SSTable record contain?
Each entry stores key and value byte lengths, sequence number, tombstone flag, and UTF-8 key/value bytes. The file header stores a magic value, format version, generation, and record count.

### 29. What ordering does the SSTable use?
Flush iterates the sorted skip-list map, so output keys are sorted lexicographically by Java `String` ordering. This is why MemTable order is useful for file generation.

### 30. What is the manifest?
`JAVA_MANIFEST` locally (and `lsm-java/MANIFEST` in S3) lists the Java table generations and levels plus a sequence floor. It lets startup find the files that belong to the Java engine.

### 31. Why does Java use a separate manifest and S3 prefix?
The previous C++ SSTable format is different. Java uses `JAVA_MANIFEST` and the `lsm-java/` S3 prefix so it does not parse, overwrite, or delete C++ table files by mistake.

### 32. Are old C++ SSTables migrated automatically?
No. They remain untouched but are not imported. The Java engine can replay compatible unflushed WAL entries, but it does not decode the old SSTable format. Back up or separately convert old table data before relying on it.

### 33. How does compaction merge records?
It reads records from every table in the current table list, keeps the highest-sequence record per key in a sorted map, removes keys whose winning record is a tombstone, writes one output table, deletes the old table files/objects, updates the manifest, and clears the cache.

### 34. What happens to tombstones during compaction?
A winning tombstone is dropped after all current tables have been considered. That is safe only because this compaction merges all tables known to this Java engine; it is not a partial leveled merge with lower levels left unread.

### 35. What automatic compaction is implemented?
After a flush, the engine counts level-0 tables. If the count is at least `L0_COMPACTION_TRIGGER`, it runs the same full-merge compaction and emits a level-1 output table.

### 36. What is size-tiered compaction in general?
A size-tiered policy groups similarly sized files and merges a group when enough accumulate. It often reduces write amplification compared with frequent small rewrites, but can leave many files and increase read amplification.

### 37. What is leveled compaction in general?
A leveled policy maintains sorted, non-overlapping files within levels and merges data downward as levels grow. It can keep point reads efficient, but rewrites data more often and can increase write amplification.

### 38. What is universal compaction in general?
Universal compaction, often associated with tiered designs, selects runs based on size ratios and overlap to limit write amplification. It can allow more overlapping files, increasing read work and temporary space needs.

### 39. Which compaction policies does this engine actually support?
The UI offers `size-tiered`, `leveled`, and `universal`, and saves the selected name. The engine does not branch on `COMPACTION_POLICY`: all automatic and manual compactions use the same all-table merge into one level-1 output. Therefore the three choices are currently labels/settings, not three working algorithms.

### 40. What is the biggest current compaction limitation?
The merge reads all table contents into a `TreeMap` and materializes the output in memory. It is a learning implementation, not a bounded-memory production compactor; large data sets can require substantial heap and temporary space.

## 4. Read path, Bloom filter, cache, and lookup trace

### 41. What is the intended read order?
Check the MemTable first, then the block/key cache, then SSTables newest-to-oldest. A tombstone is a definitive deleted result; a live record returns its value; no match is a miss.

### 42. Why check the MemTable first?
The MemTable contains the latest in-process update and avoids disk access. If a key was deleted or overwritten after its old SSTable version was written, the MemTable must win.

### 43. What does the cache store in this Java version?
The `LinkedHashMap` is access-ordered and bounded approximately by `BLOCK_CACHE_SIZE_MB * 8192` entries. On an SSTable hit, it stores a placeholder record rather than the actual value. This is a current implementation defect: a subsequent API GET for that cached key can return an empty string. The cache should store the real value (and ideally distinguish an empty value from a miss) before being treated as correct.

### 44. Is cache size really measured in bytes?
No. The UI says MB, but the current code limits entry count to roughly 8192 entries per configured MB. It does not account for key/value sizes. So it is a rough capacity control, not a byte-accurate memory budget.

### 45. What does a Bloom filter do?
A Bloom filter quickly says a key is definitely absent or possibly present. It may produce false positives, which cause extra reads; a correctly built filter must not produce false negatives.

### 46. How is the Java Bloom filter built?
At table load, the engine rebuilds a 65,536-bit `BitSet` from every table key and sets three positions derived from `Objects.hash(key, seed)`. It is rebuilt from SSTable contents rather than persisted as a separate on-disk structure.

### 47. Is `BLOOM_FPP` active?
No. `BLOOM_FPP` is saved and shown in settings, but the implementation uses a fixed 65,536-bit filter and three hash positions. Changing the UI field currently does not resize or reconfigure the filter.

### 48. What does `minKey`/`maxKey` range rejection do?
Before Bloom checks, a key below a table's minimum or above its maximum can be rejected without scanning its records. This is a cheap per-file range check.

### 49. What does the sparse index contain?
The engine creates metadata entries every 16 records during table inspection. The dashboard can display these anchors and offsets as an educational SSTable view.

### 50. Does point lookup use the sparse index to seek?
No. `tableRecord` checks range and Bloom metadata, then scans records from the start of the file's record section. It does not seek to the sparse index anchor. The index is currently inspection metadata, not an active acceleration structure.

### 51. How does the table scan stop early?
Records are sorted, so the scan can stop once the stored key compares greater than the requested key. A match returns the value or tombstone. A miss scans until this ordering boundary or the end of the table.

### 52. How are multiple SSTables searched?
The engine checks the table list in reverse order, favoring newer tables. A table miss allows it to continue to older tables. A match or tombstone ends the search.

### 53. What does the lookup trace show?
`/api/get-trace` returns the key, found state, path label, value, and explanatory steps about MemTable, cache, and SSTable checks. It is an educational summary; it does not expose every internal branch or the actual sparse-index traversal because no such traversal occurs.

### 54. What are Bloom rejects in metrics?
They count table candidates rejected by key range or by one of the Bloom bits. They are not the number of all failed queries; one absent query may reject multiple tables.

### 55. How does the S3-backed read behave?
The service reads from a local SSTable file when present. If a local file is missing, it downloads the full S3 object, writes it into the data directory, and then reads locally. This implementation does not issue S3 byte-range reads.

## 5. Tuning settings and what they really do

### 56. How are engine settings saved?
`POST /api/config` writes recognized values to `storage.env` in the data directory. The UI says to restart for settings to apply. The simulation settings are separate and stored in browser local storage.

### 57. What does `MEMTABLE_SIZE_MB` do?
This is the main active storage tuning setting. The engine estimates MemTable bytes from UTF-8 key/value bytes plus a fixed 32-byte allowance per entry, then flushes when the estimate reaches the configured MB threshold. It is an approximation of heap use.

### 58. What happens if the MemTable limit is too small?
It flushes more often, creating more L0 files, more manifest/S3 writes, and more compaction pressure. This can bound mutable memory but raise write amplification and read amplification.

### 59. What happens if the MemTable limit is too large?
Fewer flushes can reduce file and compaction overhead, but more data remains volatile in memory and larger flushes need more temporary memory and I/O at once.

### 60. What does `WAL_FLUSH_THRESHOLD_MB` do?
Nothing in the current Java engine. It is shown and saved, but no code checks the WAL size against it. WAL is truncated when MemTable flush runs due to the MemTable threshold or explicit compaction flow.

### 61. What does `SSTABLE_SIZE_MB` do?
Nothing currently. Flush writes the entire MemTable snapshot as one table and does not split output by this setting.

### 62. What does `BLOCK_SIZE_KB` do?
Nothing currently. There are no independently sized data blocks in the Java SSTable format or block-level reads.

### 63. What does `BLOCK_CACHE_SIZE_MB` do?
It affects the maximum number of cache entries using the rough `MB * 8192` formula. Despite its name, this is not a measured MB limit and, because cached values are placeholders, it currently needs a correctness fix.

### 64. What does `BLOOM_FPP` do?
Nothing currently. The fixed Bloom filter configuration ignores it. The dashboard can persist a new value, but it has no impact on filter size or hash count.

### 65. What does `L0_COMPACTION_TRIGGER` do?
This is active. Once the number of L0 tables reaches the configured threshold after a flush, automatic full-table compaction starts. A lower number compacts sooner; a higher number allows more L0 files to accumulate.

### 66. What does `MAX_LEVELS` do?
Nothing in current compaction. The output is marked L1 and there is no level growth or maximum-level enforcement.

### 67. What does `WRITE_BUFFER_COUNT` do?
Nothing currently. There is one active MemTable and no rotation among multiple immutable write buffers.

### 68. What does `COMPACTION_POLICY` do?
It is saved and shown in the UI but is not read by the compaction algorithm. Changing the selection does not change file selection or merge strategy.

### 69. Which parameters should be trusted for experiments today?
Use `MEMTABLE_SIZE_MB` and `L0_COMPACTION_TRIGGER` for actual engine behavior. Treat the other listed storage fields as UI placeholders until their code paths are implemented. Verify each change by inspecting the source and API behavior.

### 70. Why document inactive settings explicitly?
Because a control in a dashboard can look functional even when it only persists a value. Calling this out prevents misleading performance conclusions and makes future implementation work measurable.

## 6. Performance measurement and benchmark interpretation

### 71. What performance metrics does `/api/metrics` expose?
It returns operation counts, average latency, P50/P90/P99 bucket estimates, process-lifetime throughput, cache counters, Bloom rejects, SSTable reads, flush/compaction counts, storage bytes, and request counters.

### 72. How is an operation's latency timed?
PUT, DELETE, and GET capture `System.nanoTime()` before the engine operation and convert elapsed time to microseconds afterward. The measurement includes synchronous work such as WAL force and a threshold-triggered flush.

### 73. How is average latency calculated?
The code accumulates elapsed microseconds and divides by the number of counted reads or writes. It is an arithmetic mean and can be pulled upward by occasional slow flushes or S3 calls.

### 74. How are P50, P90, and P99 calculated?
Latencies are placed into fixed buckets ending at 50, 100, 250, 500, 1000, 2500, 5000, and 10000 microseconds plus an overflow bucket. The reported percentile is a bucket boundary, not an exact percentile from stored samples.

### 75. How is throughput calculated?
The engine divides total read or write operations by seconds since process startup. It is a process-lifetime average, not a rolling-window rate. Long idle periods lower the displayed value.

### 76. Does `/api/benchmark` return a latency distribution?
No. It runs a deterministic workload and returns operation/read/write counts plus whether crash recovery was requested. Detailed latency remains in the global metrics endpoint, and the benchmark response does not isolate before/after metric snapshots.

### 77. What benchmark parameters are available?
`operations`, `readRatio`, `keySpace`, `payloadSize`, and `crashAt`. Operations are capped at 100,000; key space is forced to at least one; payload size is bounded to 1 through 1,048,576 bytes.

### 78. How does the benchmark choose operations?
It uses a fixed random seed of 42, creates keys prefixed with `bench-`, selects reads according to `readRatio`, and uses writes for the remaining operations. It does not include deletes in benchmark mode.

### 79. What does `crashAt` simulate?
After the selected operation number, it calls the engine's recovery method, which clears the volatile MemTable and replays the WAL. This is an in-process volatile-loss simulation, not killing and restarting the JVM or container.

### 80. What makes a benchmark comparison fair?
Use the same image/build, JVM options, host/container CPU and memory, data directory state, workload seed and parameters, warm-up, and run duration. Repeat runs, report distributions, and distinguish cold-cache from warm-cache results.

### 81. Why might this benchmark overstate or understate production performance?
It is single-process, deterministic, synchronous, and uses synthetic fixed payloads. It does not model network clients, mixed tenants, OS page-cache controls, realistic key distributions, or concurrent independent benchmark workers.

### 82. What is write amplification?
Write amplification is bytes written to storage divided by logical bytes written by clients. WAL, SSTable flushes, and compaction output all contribute. The current metrics expose storage size and operation counts, but do not calculate write amplification directly.

### 83. What is read amplification?
Read amplification is the amount of read work required to answer a logical query. Checking multiple tables or scanning many records increases it. The current code has SSTable read counters, but its table scan counter is coarse rather than bytes/records examined.

### 84. What is space amplification?
Space amplification is stored physical bytes relative to live logical data. Old overlapping versions and tombstones increase it until compaction. Current storage usage sums local WAL size and listed table sizes; it is not a complete S3 billing or live-data ratio.

### 85. Which metrics are missing for a serious performance study?
Useful additions include per-request histograms, bytes read/written, records scanned, per-table probe counts, compaction input/output bytes and duration, queue depth, JVM heap/GC metrics, S3 request latency, and rolling throughput windows.

## 7. Workloads, dashboard, and API

### 86. How does live simulation differ from benchmark mode?
Live simulation is a scheduled background task with editable sensor settings and persistent counters. Benchmark mode is a finite synchronous request with deterministic operation counts.

### 87. What live simulation values can be edited?
The UI stores speed, payload bytes, key space, read ratio, delete ratio, sensor enable flags, and per-sensor rates in browser local storage, then sends them to `/api/simulation/start`.

### 88. Are sensor rates fully honored by the backend?
Not currently. The Java scheduler chooses uniformly among enabled sensors and schedules by speed. It reads the configured rate map but does not weight selection or schedule each sensor at its requested rate. The UI's per-sensor rate labels therefore overstate what the backend does.

### 89. How often does the simulation task run?
Its period is `max(1, 100000 / speed)` milliseconds. At speed 100 this is 1000 ms, so the current implementation schedules about one operation per second, regardless of the sum of displayed sensor rates.

### 90. What dashboard API routes are important?
Core routes include `GET /health`, `GET /api/status`, `GET /api/metrics`, `GET /api/wal`, `GET /api/sstables`, `GET /api/get?key=...`, `GET /api/get-trace?key=...`, `POST /api/put`, `POST /api/delete`, `POST /api/compact`, `POST /api/crash`, `POST /api/benchmark`, and `/api/simulation/*`.

### 91. What happens when configuration is saved?
The recognized engine settings are serialized into `storage.env`. Most values are read from that file dynamically by helper methods, though some are currently no-op placeholders. Simulation settings are saved in local storage until a start request sends them to the backend.

### 92. How does the crash page work?
It calls `/api/crash`, which stops the simulation, records the current MemTable key count, replays the WAL into a fresh MemTable, and returns replay statistics. SSTables remain present.

### 93. What does clear-all delete?
It stops simulation, removes Java tables listed in the in-memory manifest, deletes the Java manifest object and local file, clears in-memory counters and cache, and truncates the local WAL. It does not delete old C++ SSTables not listed by the Java manifest.

### 94. What is the request error behavior?
Unknown routes return JSON with HTTP 404. Exceptions in route handling return JSON with HTTP 500 and are printed as structured JSON log lines to stderr.

### 95. How can I manually verify a write and read?
Start the backend, POST `{"key":"sensor-1","value":"ok"}` to `/api/put`, then GET `/api/get?key=sensor-1`. The route currently resolves the value and then performs a second engine lookup for counters/cache, so the first table hit may probe twice. Repeat the GET to expose the placeholder-value cache defect described in question 43.

## 8. AWS operations, durability, and limitations

### 96. What is stored in S3?
When `S3_BUCKET` is set, new Java SSTables and the Java manifest are uploaded beneath `lsm-java/`. Credentials are provided by the AWS SDK chain. Local WAL durability still depends on the mounted data volume.

### 97. Does S3 replace the local WAL?
No. The WAL is local. If an EC2 host and its persistent data volume are both lost before a flush, unflushed writes are lost. S3 currently protects flushed Java tables and the manifest.

### 98. What should the EC2 role allow?
At minimum, allow `GetObject`, `PutObject`, and `DeleteObject` for `lsm-java/MANIFEST` and `lsm-java/sstables/*` in the application bucket. The deployment role also needs its separate ECR and CloudWatch permissions.

### 99. What production risks remain in this learning implementation?
The cache's placeholder value can return incorrect data, sparse-index metadata is not used for point seeks, compaction materializes all records in heap, no WAL checksum exists, several controls are no-ops, and the S3 path downloads whole table objects rather than range reads. Load-test and fix these before treating it as production storage.

### 100. What is a good end-to-end query example?
Suppose `temperature-sensor-7` has value `21.4`. A PUT appends sequence 12 to the WAL, then inserts `(key, value, 12)` into the MemTable. A GET checks the MemTable first and returns `21.4`. Later, when the MemTable byte estimate reaches its limit, flush writes sorted records to a new L0 SSTable, uploads it to `lsm-java/sstables/table-N.sst`, publishes the manifest, and truncates the WAL. A later GET misses the MemTable, checks the cache, applies table min/max and Bloom checks, scans the local table records in key order, finds sequence 12, and returns it. If a newer DELETE with sequence 13 is flushed, the tombstone wins; compaction keeps the highest sequence for the key and drops that winning tombstone while rewriting the remaining live records.

## Example: traverse the read pipeline

```text
GET /api/get?key=temperature-sensor-7
  -> decode query parameter
  -> Engine.value(key)
       -> MemTable lookup
       -> cache lookup
       -> newest SSTable to oldest SSTable
            -> key outside min/max? reject this file
            -> Bloom says definitely absent? reject this file
            -> scan sorted record section until match or key is passed
            -> return value, tombstone, or no match
  -> Engine.get(key) updates read/cache/Bloom metrics
  -> serialize { found, key, value } as JSON
```

The diagram reflects the current route order. In particular, the route calls `value()` before `get()`, so a first table read can scan twice; the timed `get()` probe does not include the first probe. Cache entries currently hold placeholders, so repeat GETs are a known correctness issue until the cache stores real values. The sparse index is returned by `/api/sstable-detail` but is not used to jump to a record in the current read implementation.

## Example: traverse a write and flush

```text
POST /api/put { key, value }
  -> acquire engine lock
  -> increment sequence
  -> append binary WAL record and force the file channel
  -> update sorted MemTable and invalidate key cache entry
  -> if estimated MemTable bytes >= MEMTABLE_SIZE_MB:
       serialize sorted records into one immutable SSTable
       upload SSTable if S3 is enabled
       publish JAVA_MANIFEST locally and to S3
       clear MemTable and truncate/force WAL
       if L0 count >= L0_COMPACTION_TRIGGER: full merge compaction
  -> return { ok, sequence, key }
```

## Suggested implementation order for improving the engine

1. Fix the cache to store and return actual values, and test empty string values separately from cache misses.
2. Make point lookup seek from the sparse index and count records/bytes actually scanned.
3. Implement true configurable Bloom sizing from `BLOOM_FPP` and persist or consistently rebuild its metadata.
4. Decide which compaction policy to implement first; make its file-selection algorithm respond to `COMPACTION_POLICY`, `MAX_LEVELS`, and measured file sizes.
5. Split SSTables by `SSTABLE_SIZE_MB` and define actual block boundaries before wiring `BLOCK_SIZE_KB`.
6. Add a byte-accounted cache and a WAL-size policy, then wire `BLOCK_CACHE_SIZE_MB` and `WAL_FLUSH_THRESHOLD_MB` to them.
7. Add real weighted/rate-based sensor scheduling and return elapsed-time plus latency distributions from each benchmark run.
8. Add WAL checksums and validate recovery against corrupted as well as truncated records.
9. Add bounded-memory streaming compaction and S3 range reads before large-table workloads.
