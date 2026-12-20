# LSM Lab

LSM Lab is a Java 21 storage-engine service with a React/Vite dashboard. The backend exposes a JSON HTTP API for key/value operations, WAL recovery, SSTable inspection, compaction, workload simulation, and performance metrics. AWS S3 stores durable SSTables and the manifest; a persistent local volume stores the write-ahead log and local table cache.

## Java backend

The backend is a standalone Java 21 application built with Maven. It uses the JDK HTTP server and a bounded worker pool, so the service does not need a heavyweight web framework for its small REST surface. Jackson handles JSON input and output. Maven Shade packages the runtime and dependencies into one executable jar.

The LSM engine uses `ConcurrentSkipListMap` for sorted in-memory records, immutable record values, and a `ReentrantLock` to coordinate sequence allocation and durable mutations. WAL records use `FileChannel` and `force(true)` before a write is acknowledged. Recovery replays valid records and removes a torn trailing record. Flushes create immutable SSTables with sequence numbers and tombstones; compaction retains each key's newest sequence and drops winning tombstones.

SSTables include a Bloom filter and a sparse index used for inspection in the dashboard. Table metadata, WAL entries, simulation state, and latency metrics feed the existing dashboard API. Live simulation uses `ScheduledExecutorService`, and shutdown hooks stop the server and simulation cleanly.

## Run locally

Requirements: JDK 21, Maven, and Node.js.

Build and start the backend from `lsm engine`:

```powershell
mvn package
java -jar target/lsm-engine.jar
```

The backend listens on `http://127.0.0.1:8080` by default and stores data under `lsm engine/data`. You can also run `lsm engine/run-backend.cmd` on Windows. Set `LSM_BIND_ADDRESS=0.0.0.0` when the service needs to listen inside a container.

Start the dashboard from `frontend`:

```powershell
npm install
npm run dev
```

Or run `start-all.cmd` from the repository root to start the local backend and frontend in separate windows.

## AWS and S3

The backend uses AWS SDK for Java 2.x and `DefaultCredentialsProvider`, so AWS deployments can use the EC2 instance role without long-lived keys. Configure:

- `AWS_REGION` for the bucket region.
- `S3_BUCKET` to enable S3 table storage.
- `S3_ENDPOINT` and `S3_FORCE_PATH_STYLE` when using MinIO or another S3-compatible endpoint.
- `LSM_PORT`, `LSM_DATA_DIR`, and `LSM_BIND_ADDRESS` for service startup.

Java manifests and SSTables use the `lsm-java/` prefix. The local WAL stays on the persistent `/data` volume. Keep this volume across container replacement to preserve unflushed writes. Existing C++ SSTables are left untouched because their binary format differs; existing WAL records can be replayed by the Java backend.

The Docker image builds with Maven and Java 21, then runs on the Java 21 JRE as an unprivileged user. The runtime sets a container-aware heap limit with `MaxRAMPercentage` and exits on an out-of-memory failure. The existing CodeBuild/ECR/EC2 pipeline continues building and deploying the backend image alongside the frontend image.

For local containers, `docker compose up -d` starts the app. `docker compose --profile s3 up -d` also starts the local MinIO service.

## API and dashboard

The existing frontend contract is preserved under `/api/*`. Main routes include `/api/put`, `/api/get`, `/api/delete`, `/api/status`, `/api/metrics`, `/api/wal`, `/api/sstables`, `/api/sstable-detail`, `/api/compact`, `/api/crash`, `/api/simulation/*`, and `/api/benchmark`. `/health` returns a lightweight health response.

## Study notes

For a detailed 100-question guide to the Java architecture, WAL, MemTable, query/compaction paths, metrics, parameters, tradeoffs, and current implementation gaps, see [JAVA_ARCHITECTURE_100_QA.md](JAVA_ARCHITECTURE_100_QA.md).

## Project layout

- `lsm engine/src/main/java/com/lsmlab/Main.java` — HTTP service, LSM engine, WAL, SSTable, and AWS S3 integration.
- `lsm engine/pom.xml` — Java 21 dependencies and executable jar packaging.
- `lsm engine/Dockerfile` — multi-stage Java build and non-root runtime image.
- `deploy/aws/` and `buildspec.yml` — existing AWS build and deployment pipeline.
- `frontend/` — React/Vite dashboard.
