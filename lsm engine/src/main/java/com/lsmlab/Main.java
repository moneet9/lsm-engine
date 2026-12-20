package com.lsmlab;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Starts the HTTP API and owns the storage engine implementation. */
public final class Main {
  static final ObjectMapper JSON = new ObjectMapper();
  static String env(String name, String fallback) {
    String v = System.getenv(name);
    return v == null || v.isBlank()?fallback:v;
  }

  static Map<String, Object> map(Object... values) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < values.length; i += 2)m.put((String)values[i], values[i+1]);
    return m;
  }

  static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String esc(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t",
    "\\t");
  }

  static int integer(Map<String, Object> m, String key, int fallback) {
    try {
      return ((Number)m.getOrDefault(key, fallback)).intValue();
    } catch (Exception e) {
      return fallback;
    }
  }

  static final class Record {
    final String value;
    final boolean deleted;
    final long seq;
    Record(String v, boolean d, long s) {
      value = v;
      deleted = d;
      seq = s;
    }
  }
  record WalEntry(long seq, String op, String key, String value) {
  }
  record Table(String name, int level, long generation, long bytes, List<Map.Entry<String, Long>> index,
  BitSet bloom, String min, String max, int records) {
  }

  static final class Engine {
    // Mutable records stay in the ordered MemTable until a flush creates an immutable table.
    final Path dir, wal;
    final ConcurrentSkipListMap<String, Record> mem = new ConcurrentSkipListMap<>();
    final ReentrantLock lock = new ReentrantLock();
    final Map<String, Record> cache = new LinkedHashMap<>(128, .75f, true);
    final List<Table> tables = new ArrayList<>();
    final S3Client s3;
    final String bucket;
    final long started = System.nanoTime();
    final long[] wrBuckets = new long[9], rdBuckets = new long[9];
    long sequence, readOps, writeOps, misses, hits, diskReads, bloomRejects, flushes, compactions, writeUs,
    readUs, s3ObjectReads;
    long simulationWrites, simulationReads;
    boolean simulationRunning;
    String simulationError = "";
    ScheduledExecutorService simulator;
    int simSpeed = 100, simReads = 20, simDeletes = 10, simPayload = 256, simKeys = 1000;
    final Map<String, Integer> rates = new ConcurrentHashMap<>();
    final Map<String, Boolean> enabled = new ConcurrentHashMap<>();
    final String[] sensorNames = {
      "temperature", "humidity", "airQuality", "noise", "trafficCount", "parkingOccupancy", "vibration"
    };
    final String[] sensorKeys = {
      "temperature", "humidity", "air-quality", "noise", "traffic-count", "parking", "vibration"
    };
    final Map<String, String> config = new LinkedHashMap<>();
    Engine(Path path) throws IOException {
      dir = path;
      Files.createDirectories(dir);
      wal = dir.resolve("wal.log");
      bucket = env("S3_BUCKET", "");
      String endpoint = env("S3_ENDPOINT", "");
      boolean pathStyle = Boolean.parseBoolean(
        env("S3_FORCE_PATH_STYLE", endpoint.isBlank() ? "false" : "true")
      );
      var s3Builder = S3Client.builder()
        .region(Region.of(env("AWS_REGION", "ap-southeast-2")))
        .credentialsProvider(DefaultCredentialsProvider.create())
        .serviceConfiguration(
          S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build()
        );
      if (!endpoint.isBlank()) {
        s3Builder.endpointOverride(URI.create(endpoint));
      }
      s3 = bucket.isBlank() ? null : s3Builder.build();
      config.put("MEMTABLE_SIZE_MB", "1");
      config.put("WAL_FLUSH_THRESHOLD_MB", "1");
      config.put("SSTABLE_SIZE_MB", "4");
      config.put("BLOCK_SIZE_KB", "4");
      config.put("BLOCK_CACHE_SIZE_MB", "16");
      config.put("BLOOM_FPP", "0.01");
      config.put("L0_COMPACTION_TRIGGER", "4");
      config.put("MAX_LEVELS", "3");
      config.put("WRITE_BUFFER_COUNT", "2");
      config.put("COMPACTION_POLICY", "leveled");
      loadConfig();
      loadTables();
      recover();
      for (int i = 0; i < sensorNames.length; i++) {
        rates.put(sensorNames[i], new int[] {
          1, 1, 1, 5, 10, 1, 50
        }
        [i]);
        enabled.put(sensorNames[i], true);
      }
    }

    boolean s3Enabled() {
      return s3 != null;
    }

    String s3key(String key) {
      return "lsm-java/"+key;
    }

    byte[] remote(String key) {
      try {
        GetObjectRequest request = GetObjectRequest.builder()
          .bucket(bucket)
          .key(s3key(key))
          .build();
        ResponseBytes<GetObjectResponse> response = s3.getObjectAsBytes(request);
        return response.asByteArray();
      } catch (NoSuchKeyException e) {
        return null;
      } catch (S3Exception e) {
        if (e.statusCode() == 404) return null;
        throw e;
      }
    }

    void upload(String key, byte[] bytes) {
      if (s3 != null)s3.putObject(PutObjectRequest.builder().bucket(bucket).key(s3key(key)).build(),
        RequestBody.fromBytes(bytes));
    }

    void deleteRemote(String key) {
      if (s3 != null)s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(s3key(key)).build());
    }

    long size(String key, String fallback) {
      try {
        return Long.parseLong(config.getOrDefault(key, fallback));
      } catch (Exception e) {
        return Long.parseLong(fallback);
      }
    }

    void loadConfig() {
      try {
        for (String line:Files.readAllLines(dir.resolve("storage.env"))) {
          int x = line.indexOf('=');
          if (x>0 && config.containsKey(line.substring(0, x)))config.put(line.substring(0, x), line.substring(x+1));
        }
      } catch (IOException ignored) {
      }
    }

    void saveConfig(Map<String, Object> body) throws IOException {
      for (String k:config.keySet())if (body.containsKey(k))config.put(k, String.valueOf(body.get(k)));
      StringBuilder contents = new StringBuilder();
      for (var entry : config.entrySet()) {
        contents.append(entry.getKey())
          .append('=')
          .append(entry.getValue())
          .append('\n');
      }
      Files.writeString(dir.resolve("storage.env"), contents);
    }

    /** Rebuilds the volatile MemTable from the durable WAL tail. */
    void recover() throws IOException {
      for (WalEntry e:replay()) {
        sequence = Math.max(sequence, e.seq);
        mem.put(e.key, new Record(e.value, e.op.equals("DEL"), e.seq));
      }
    }

    /** Appends one little-endian WAL record and forces it before returning. */
    void append(String op, String key, String value, long seq) throws IOException {
      byte[] operationBytes = op.getBytes(StandardCharsets.UTF_8);
      byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
      byte[] valueBytes = value.getBytes(StandardCharsets.UTF_8);
      ByteBuffer b = ByteBuffer.allocate(
        24 + operationBytes.length + keyBytes.length + valueBytes.length
      ).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      b.putInt(0x4c534d31)
        .putLong(seq)
        .putInt(operationBytes.length)
        .putInt(keyBytes.length)
        .putInt(valueBytes.length)
        .put(operationBytes)
        .put(keyBytes)
        .put(valueBytes)
        .flip();
      try(FileChannel c = FileChannel.open(wal, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
        StandardOpenOption.APPEND)) {
        while (b.hasRemaining())c.write(b);
        c.force(true);
      }
    }

    List<WalEntry> replay() throws IOException {
      List<WalEntry> out = new ArrayList<>();
      if (!Files.exists(wal)) return out;
      try(RandomAccessFile f = new RandomAccessFile(wal.toFile(), "rw")) {
        while (f.getFilePointer()<f.length()) {
          long at = f.getFilePointer();
          if (f.length()-at<24) {
            f.setLength(at);
            break;
          }
          int magic = Integer.reverseBytes(f.readInt());
          long seq = Long.reverseBytes(f.readLong());
          int operationLength = Integer.reverseBytes(f.readInt());
          int keyLength = Integer.reverseBytes(f.readInt());
          int valueLength = Integer.reverseBytes(f.readInt());
          if (magic != 0x4c534d31
            || operationLength < 0 || operationLength > 1024
            || keyLength < 0 || keyLength > 16777216
            || valueLength < 0 || valueLength > 268435456) {
            throw new IOException("corrupt WAL record at byte " + at);
          }
          if (f.length() - f.getFilePointer() < (long) operationLength + keyLength + valueLength) {
            f.setLength(at);
            break;
          }
          byte[] operationBytes = new byte[operationLength];
          byte[] keyBytes = new byte[keyLength];
          byte[] valueBytes = new byte[valueLength];
          f.readFully(operationBytes);
          f.readFully(keyBytes);
          f.readFully(valueBytes);
          out.add(new WalEntry(
            seq,
            new String(operationBytes, StandardCharsets.UTF_8),
            new String(keyBytes, StandardCharsets.UTF_8),
            new String(valueBytes, StandardCharsets.UTF_8)
          ));
        }
      }
      return out;
    }

    void put(String key, String value) throws IOException {
      long t = System.nanoTime();
      lock.lock();
      try {
        long seq = ++sequence;
        append("PUT", key, value, seq);
        mem.put(key, new Record(value, false, seq));
        cache.remove(key);
        writeOps++;
        if (memBytes() >= size("MEMTABLE_SIZE_MB", "1")*1048576)flush(true);
      } finally {
        lock.unlock();
      }
      latency(wrBuckets, true, (System.nanoTime()-t)/1000);
    }

    void delete(String key) throws IOException {
      long t = System.nanoTime();
      lock.lock();
      try {
        long seq = ++sequence;
        append("DEL", key, "", seq);
        mem.put(key, new Record("", true, seq));
        cache.remove(key);
        writeOps++;
        if (memBytes() >= size("MEMTABLE_SIZE_MB", "1")*1048576)flush(true);
      } finally {
        lock.unlock();
      }
      latency(wrBuckets, true, (System.nanoTime()-t)/1000);
    }

    long memBytes() {
      long n = 0;
      for (var e:mem.entrySet())n+= e.getKey().getBytes(StandardCharsets.UTF_8).length+e.getValue().value.getBytes(StandardCharsets.UTF_8).length+32;
      return n;
    }

    boolean get(String key) {
      long t = System.nanoTime();
      boolean found = false;
      lock.lock();
      try {
        readOps++;
        Record r = mem.get(key);
        if (r != null)found = !r.deleted;
        else if (cache.containsKey(key)) {
          hits++;
          found = true;
        } else {
          for (int i = tables.size()-1; i >= 0; i--) {
            Boolean x = tableGet(tables.get(i), key);
            if (x != null) {
              found = x;
              break;
            }
          }
          if (found)cache.put(key, new Record("", false, 0));
          while (cache.size()>Math.max(1, size("BLOCK_CACHE_SIZE_MB", "16")*8192))cache.remove(cache.keySet().iterator().next());
        }
        if (!found)misses++;
      } finally {
        lock.unlock();
        latency(rdBuckets, false, (System.nanoTime()-t)/1000);
      }
      return found;
    }

    String value(String key) {
      Record r = mem.get(key);
      if (r != null) return r.deleted?null:r.value;
      if (cache.containsKey(key)) return "";
      for (int i = tables.size()-1; i >= 0; i--) {
        Record x = tableRecord(tables.get(i), key);
        if (x != null) return x.deleted?null:x.value;
      }
      return null;
    }

    byte[] tableBytes(Table t) {
      try {
        return Files.readAllBytes(dir.resolve(t.name));
      } catch (IOException e) {
        byte[] x = remote("sstables/"+t.name);
        if (x == null) throw new UncheckedIOException(e);
        s3ObjectReads++;
        try {
          Files.write(dir.resolve(t.name), x);
          return x;
        } catch (IOException z) {
          throw new UncheckedIOException(z);
        }
      }
    }

    Table decodeTable(String name, int level, long generation) throws IOException {
      byte[] data = Files.readAllBytes(dir.resolve(name));
      DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
      if (in.readInt() != 0x4c534d4a || in.readInt() != 1) throw new IOException("unsupported Java SSTable: "+name);
      long gen = in.readLong();
      int count = in.readInt();
      List<Map.Entry<String, Long>> index = new ArrayList<>();
      BitSet bloom = new BitSet(65536);
      String min = "", max = "";
      for (int i = 0; i < count; i++) {
        long offset = data.length - in.available();
        int kl = in.readInt(), vl = in.readInt();
        long seq = in.readLong();
        boolean deleted = in.readBoolean();
        byte[] kb = in.readNBytes(kl), vb = in.readNBytes(vl);
        String key = new String(kb, StandardCharsets.UTF_8);
        if (i%16 == 0)index.add(Map.entry(key, offset));
        if (i == 0)min = key;
        max = key;
        for (int seed = 0;seed<3;seed++)bloom.set(Math.floorMod(Objects.hash(key, seed), 65536));
      }
      return new Table(name, level, gen, data.length, index, bloom, min, max, count);
    }

    void loadTables() throws IOException {
      Path m = dir.resolve("JAVA_MANIFEST");
      if (!Files.exists(m) && s3 != null) {
        byte[] remoteManifest = remote("MANIFEST");
        if (remoteManifest != null)Files.write(m, remoteManifest);
      }
      if (Files.exists(m))for (String line:Files.readAllLines(m)) {
        String[] p = line.trim().split("\\s+", 3);
        if (p.length == 3 && !p[2].startsWith("SEQ:")) {
          long gen = Long.parseLong(p[0]);
          int level = Integer.parseInt(p[1]);
          Path file = dir.resolve(p[2]);
          if (!Files.exists(file)) {
            byte[] x = remote("sstables/"+p[2]);
            if (x != null)Files.write(file, x);
          }
          if (Files.exists(file))tables.add(decodeTable(p[2], level, gen));
        } else if (p.length == 3 && p[2].startsWith("SEQ:"))sequence = Long.parseLong(p[2].substring(4));
      }
    }

    void publishManifest() throws IOException {
      StringBuilder b = new StringBuilder("0 0 SEQ:").append(sequence).append('\n');
      for (Table t:tables)b.append(t.generation).append(' ').append(t.level).append(' ').append(t.name).append('\n');
      Path tmp = dir.resolve(".JAVA_MANIFEST.tmp");
      Files.writeString(tmp, b);
      upload("MANIFEST", Files.readAllBytes(tmp));
      Files.move(tmp, dir.resolve("JAVA_MANIFEST"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Writes the sorted MemTable to a new SSTable before truncating the WAL. */
    void flush(boolean auto) throws IOException {
      if (mem.isEmpty()) return;
      List<Map.Entry<String, Record>> data = new ArrayList<>(mem.entrySet());
      long gen = tables.stream().mapToLong(Table::generation).max().orElse(0)+1;
      String name = "table-"+gen+".sst";
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      DataOutputStream out = new DataOutputStream(bytes);
      out.writeInt(0x4c534d4a);
      out.writeInt(1);
      out.writeLong(gen);
      out.writeInt(data.size());
      for (var e:data) {
        byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8), v = e.getValue().value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(k.length);
        out.writeInt(v.length);
        out.writeLong(e.getValue().seq);
        out.writeBoolean(e.getValue().deleted);
        out.write(k);
        out.write(v);
      }
      out.flush();
      Path file = dir.resolve(name);
      Files.write(file, bytes.toByteArray(), StandardOpenOption.CREATE_NEW);
      upload("sstables/"+name, bytes.toByteArray());
      Table table = decodeTable(name, 0, gen);
      tables.add(table);
      publishManifest();
      mem.clear();
      try(FileChannel c = FileChannel.open(wal, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
        c.truncate(0);
        c.force(true);
      }
      flushes++;
      if (auto && tables.stream().filter(x->x.level == 0).count() >= size("L0_COMPACTION_TRIGGER", "4"))compact();
    }

    Record tableRecord(Table table, String key) {
      if (key.compareTo(table.min)<0 || key.compareTo(table.max)>0) {
        bloomRejects++;
        return null;
      }
      for (int seed = 0;seed<3;seed++)if (!table.bloom.get(Math.floorMod(Objects.hash(key, seed), 65536))) {
        bloomRejects++;
        return null;
      }
      try {
        ByteBuffer b = ByteBuffer.wrap(tableBytes(table));
        b.position(20);
        for (int i = 0; i < table.records; i++) {
          int ks = b.getInt(), vs = b.getInt();
          long seq = b.getLong();
          boolean del = b.get() != 0;
          byte[] k = new byte[ks], v = new byte[vs];
          b.get(k);
          b.get(v);
          String stored = new String(k, StandardCharsets.UTF_8);
          if (stored.equals(key)) {
            diskReads++;
            return new Record(new String(v, StandardCharsets.UTF_8), del, seq);
          }
          if (stored.compareTo(key)>0) break;
        }
        diskReads++;
        return null;
      } catch (Exception e) {
        throw new IllegalStateException("SSTable read failed: "+table.name, e);
      }
    }
    Boolean tableGet(Table t, String key) {
      Record r = tableRecord(t, key);
      return r == null?null:!r.deleted;
    }

    /** Merges every known table, keeps the newest sequence per key, and removes winning tombstones. */
    void compact() throws IOException {
      List<Table> before = new ArrayList<>(tables);
      Map<String, Record> all = new TreeMap<>();
      for (Table t:before) {
        byte[] raw = tableBytes(t);
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.position(20);
        for (int i = 0; i < t.records; i++) {
          int ks = b.getInt(), vs = b.getInt();
          long seq = b.getLong();
          boolean del = b.get() != 0;
          byte[] k = new byte[ks], v = new byte[vs];
          b.get(k);
          b.get(v);
          String key = new String(k, StandardCharsets.UTF_8);
          Record old = all.get(key);
          if (old == null || old.seq<seq)all.put(key, new Record(new String(v, StandardCharsets.UTF_8),
            del, seq));
        }
      }
      long removed = all.values().stream().filter(x->x.deleted).count();
      all.entrySet().removeIf(e->e.getValue().deleted);
      tables.clear();
      if (!all.isEmpty()) {
        mem.putAll(all);
        flush(false);
        if (!tables.isEmpty()) {
          Table t = tables.remove(tables.size()-1);
          tables.add(new Table(t.name, 1, t.generation, t.bytes, t.index, t.bloom, t.min, t.max, t.records));
        }
      }
      for (Table t:before) {
        Files.deleteIfExists(dir.resolve(t.name));
        deleteRemote("sstables/"+t.name);
      }
      publishManifest();
      compactions++;
      cache.clear();
      lastTombstones = removed;
    }
    long lastTombstones;
    void clear() throws IOException {
      stop();
      for (Table t:tables) {
        Files.deleteIfExists(dir.resolve(t.name));
        deleteRemote("sstables/"+t.name);
      }
      deleteRemote("MANIFEST");
      tables.clear();
      mem.clear();
      cache.clear();
      sequence = readOps = writeOps = misses = hits = diskReads = bloomRejects = flushes = compactions = 0;
      lastTombstones = 0;
      Files.write(wal, new byte[0]);
      Files.deleteIfExists(dir.resolve("JAVA_MANIFEST"));
    }

    void latency(long[] buckets, boolean write, long micros) {
      if (write)writeUs+= micros;
      else readUs+= micros;
      long[] bounds = {
        50, 100, 250, 500, 1000, 2500, 5000, 10000, Long.MAX_VALUE
      };
      int i = 0;
      while (i < 8 && micros>bounds[i])i++;
      buckets[i]++;
    }

    long percentile(long[] b, double q) {
      long total = Arrays.stream(b).sum();
      if (total == 0) return 0;
      long target = (long)Math.ceil(total*q), seen = 0;
      long[] limits = {
        50, 100, 250, 500, 1000, 2500, 5000, 10000, 10001
      };
      for (int i = 0; i < b.length; i++) {
        seen+= b[i];
        if (seen >= target) return limits[i];
      }
      return 10001;
    }

    List<Map<String, Object>> preview() {
      List<Map<String, Object>> a = new ArrayList<>();
      for (var e:mem.entrySet()) {
        if (a.size() == 40) break;
        a.add(map("key", e.getKey(), "state", e.getValue().deleted?"TOMBSTONE":"VALUE", "bytes", e.getKey().length()+e.getValue().value.length()));
      }
      return a;
    }

    List<Map<String, Object>> tableList() {
      List<Map<String, Object>> a = new ArrayList<>();
      for (Table t:tables)a.add(map("name", t.name, "level", "L"+t.level, "generation", t.generation,
        "records",
      t.records, "bytes", t.bytes, "indexBytes", t.index.stream().mapToLong(e->12+e.getKey().length()).sum(),
      "indexEntries", t.index.size(), "bloomBits", 65536, "bloom", "ready", "minKey", t.min, "maxKey",
        t.max));
      return a;
    }

    Map<String, Object> status() {
      long tomb = mem.values().stream().filter(x->x.deleted).count();
      double hit = readOps == 0?0:(double)(readOps-misses)/readOps;
      List<Map<String, Object>> nodes = new ArrayList<>();
      for (var e:mem.entrySet()) {
        if (nodes.size() == 40) break;
        nodes.add(map("key", e.getKey(), "height", Math.min(8, 1+Math.floorMod(e.getKey().hashCode(),
          8))));
      }
      return map("memtableKeys", mem.size(), "memtableBytes", memBytes(), "tombstones", tomb, "sstables",
        tables.size(),
      "walBytes", walBytes(), "walRecords", safeReplay().size(), "readOps", readOps, "readMisses", misses,
      "readHitRate", hit, "memtableType", "skip list", "skiplistLevels", mem.isEmpty()?1:8, "flushCount",
      flushes, "compactionCount", compactions, "cacheSize", cache.size(), "simulationRunning", simulationRunning,
      "simulationError", simulationError, "simulationWrites", simulationWrites, "simulationReads",
        simulationReads,
      "simulationFrequencyMs", Math.max(1, 1000/simSpeed), "simulationPayloadBytes", simPayload, "memtablePreview",
      preview(), "skiplistNodes", nodes, "sstableFiles", tableList());
    }

    long walBytes() {
      try {
        return Files.exists(wal)?Files.size(wal):0;
      } catch (IOException e) {
        return 0;
      }
    }

    List<WalEntry> safeReplay() {
      try {
        return replay();
      } catch (IOException e) {
        return List.of();
      }
    }

    Map<String, Object> metrics() {
      double elapsed = Math.max(.001, (System.nanoTime()-started)/1e9);
      long usage = walBytes()+tables.stream().mapToLong(Table::bytes).sum();
      return map("memtableType", "skip list", "skiplistLevels", mem.isEmpty()?1:8, "memtableBytes",
        memBytes(),
      "sstableReadOps", diskReads, "localMirrorReadCount", s3Enabled()?0:diskReads, "s3RangeReadCount",
      0, "s3ObjectReadCount", s3ObjectReads, "bloomRejects", bloomRejects, "cacheHits", hits, "cacheMisses",
      Math.max(0, readOps-hits), "cacheSize", cache.size(), "flushCount", flushes, "compactionCount",
        compactions,
      "storageUsageBytes", usage, "writeOps", writeOps, "readOps", readOps, "writeThroughput", writeOps/elapsed,
      "readThroughput", readOps/elapsed, "avgWriteLatencyUs", writeOps == 0?0:(double)writeUs/writeOps,
      "avgReadLatencyUs", readOps == 0?0:(double)readUs/readOps, "writeP50Us", percentile(wrBuckets,
        .5),
      "writeP90Us", percentile(wrBuckets, .9), "writeP99Us", percentile(wrBuckets, .99), "readP50Us",
        percentile(rdBuckets,
      .5), "readP90Us", percentile(rdBuckets, .9), "readP99Us", percentile(rdBuckets, .99), "pendingRequests",
      0, "activeRequests", 0);
    }

    List<Map<String, Object>> walView() {
      List<Map<String, Object>> a = new ArrayList<>();
      for (WalEntry x:safeReplay())a.add(map("seq", x.seq, "timestamp", Instant.now().toString(), "operation",
      x.op, "key", x.key, "valueBytes", x.value.getBytes(StandardCharsets.UTF_8).length));
      return a;
    }

    Map<String, Object> detail(String name, String key) {
      Table t = tables.stream().filter(x->x.name.equals(name)).findFirst().orElse(null);
      if (t == null) return map("error", "SSTable not found");
      List<Map<String, Object>> idx = new ArrayList<>();
      for (int i = 0; i < t.index.size(); i++)idx.add(map("ordinal", i*16, "key", t.index.get(i).getKey(),
        "offset",
      t.index.get(i).getValue()));
      Map<String, Object> lookup = null;
      if (!key.isEmpty()) {
        boolean range = key.compareTo(t.min) >= 0 && key.compareTo(t.max) <= 0;
        List<Map<String, Object>> checks = new ArrayList<>();
        boolean maybe = range;
        for (int seed = 0;seed<3 && range;seed++) {
          int bit = Math.floorMod(Objects.hash(key, seed), 65536);
          boolean set = t.bloom.get(bit);
          checks.add(map("bit", bit, "set", set));
          maybe&= set;
        }
        String anchor = "";
        long off = 20;
        int ordinal = 0;
        for (int i = 0; i < t.index.size(); i++) {
          if (t.index.get(i).getKey().compareTo(key)>0) break;
          anchor = t.index.get(i).getKey();
          off = t.index.get(i).getValue();
          ordinal = i*16;
        }
        Record found = maybe?tableRecord(t, key):null;
        lookup = map("key", key, "inKeyRange", range, "bloomChecked", range, "bloomChecks", checks, "bloomSaysMaybe",
        maybe, "sparseAnchorKey", anchor, "sparseAnchorOrdinal", ordinal, "sparseAnchorOffset", off,
          "recordsScanned",
        found == null?0:1, "recordFound", found != null, "tombstone", found != null && found.deleted);
      }
      return map("manifest", map("generation", t.generation, "level", "L"+t.level, "file", t.name), "table",
      map("records", t.records, "bytes", t.bytes, "minKey", t.min, "maxKey", t.max), "sparseIndex", map("stride",
      16, "entries", idx), "bloomFilter", map("bitCount", 65536, "hashCount", 3, "setBits", t.bloom.cardinality(),
      "estimatedFalsePositiveRate", Math.pow((double)t.bloom.cardinality()/65536, 3), "sampleStartBit",
      0, "sampleBits", t.bloom.get(0, 128).toString()), "lookup", lookup);
    }

    Map<String, Object> trace(String key) {
      Record r = mem.get(key);
      String v = r == null?value(key):r.value;
      boolean found = r != null?!r.deleted:v != null;
      String path = r != null?(r.deleted?"MEMTABLE TOMBSTONE":"MEMTABLE"):found?"SSTABLE":"NOT FOUND";
      List<Map<String, Object>> steps = new ArrayList<>();
      String memtableResult;
      if (r == null) {
        memtableResult = "Key not present in memory.";
      } else if (r.deleted) {
        memtableResult = "Tombstone found; lookup stops and the key is treated as deleted.";
      } else {
        memtableResult = "Value found in the ordered skip list.";
      }
      steps.add(map("stage", "MemTable", "result", memtableResult));
      if (r == null) {
        boolean cacheHit = cache.containsKey(key);
        String cacheResult = cacheHit
          ? "Value returned from cache; no SSTable read needed."
          : "Cache miss; check the immutable SSTables.";
        steps.add(map("stage", "Block cache", "result", cacheResult));
        if (!cacheHit) {
          String tableResult = found
            ? "Candidate passed the Bloom checks; the sorted SSTable records were scanned."
            : "No live value was found in the current immutable tables.";
          steps.add(map("stage", "Bloom filter + sparse index", "result", tableResult));
        }
      }
      return map("key", key, "found", found, "state", found?"VALUE":r != null?"TOMBSTONE":"ABSENT", "path",
        path,
      "value", found?(v == null?"":v):"", "steps", steps);
    }

    Map<String, Object> compactResult() throws IOException {
      boolean flushed = !mem.isEmpty();
      if (flushed)flush(false);
      List<Map<String, Object>> before = tableList();
      compact();
      List<Map<String, Object>> after = tableList();
      return map("tombstonesRemoved", lastTombstones, "memtableFlushed", flushed, "before", before,
        "after",
      after, "rule", "Keep the highest sequence number for each key; drop winning tombstones after merging all current levels.");
    }

    Map<String, Object> crash() throws IOException {
      stop();
      int lost = mem.size();
      List<WalEntry> entries = replay();
      mem.clear();
      for (WalEntry e:entries) {
        sequence = Math.max(sequence, e.seq);
        mem.put(e.key, new Record(e.value, e.op.equals("DEL"), e.seq));
      }
      List<Map<String, Object>> log = new ArrayList<>();
      for (WalEntry e:entries.stream().limit(40).toList())log.add(map("sequence", e.seq, "operation",
        e.op,
      "key", e.key, "valueBytes", e.value.length()));
      List<Map<String, Object>> rebuilt = new ArrayList<>();
      for (var e:mem.entrySet()) {
        if (rebuilt.size() == 40) break;
        rebuilt.add(map("key", e.getKey(), "state", e.getValue().deleted?"TOMBSTONE":"VALUE", "bytes",
          e.getKey().length()+e.getValue().value.length()));
      }
      return map("volatileKeysCleared", lost, "walRecordsReplayed", entries.size(), "memtableKeysRebuilt",
      mem.size(), "tombstonesRebuilt", mem.values().stream().filter(x->x.deleted).count(), "sstablesAlreadyOnDisk",
      tables.size(), "replayLogTotal", entries.size(), "replayLog", log, "replayLogTruncated", entries.size()>40,
      "replayedEntries", rebuilt);
    }

    Map<String, Object> configuration() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("storage", s3Enabled()?"S3 SSTables with local WAL and manifest":"local files");
      for (var entry : config.entrySet()) {
        boolean isTextSetting = entry.getKey().equals("BLOOM_FPP")
          || entry.getKey().equals("COMPACTION_POLICY");
        Object value = isTextSetting
          ? entry.getValue()
          : Long.parseLong(entry.getValue());
        m.put(entry.getKey(), value);
      }
      return m;
    }

    void startSimulation(Map<String, Object> cfg) {
      stop();
      simPayload = Math.max(16, Math.min(1048576, integer(cfg, "payloadBytes", 256)));
      simKeys = Math.max(1, Math.min(1000000, integer(cfg, "keySpace", 1000)));
      simSpeed = Math.max(10, Math.min(1000, integer(cfg, "speed", 100)));
      simReads = Math.max(0, Math.min(100, integer(cfg, "readRatio", 20)));
      simDeletes = Math.max(0, Math.min(100-simReads, integer(cfg, "deleteRatio", 10)));
      for (String n:sensorNames) {
        enabled.put(n, Boolean.parseBoolean(String.valueOf(cfg.getOrDefault(n+"Enabled", true))));
        rates.put(n, Math.max(1, integer(cfg, n+"Rate", rates.getOrDefault(n, 1))));
      }
      simulationError = "";
      simulationRunning = true;
      simulator = Executors.newSingleThreadScheduledExecutor();
      Random random = new Random();
      simulator.scheduleAtFixedRate(()-> {
        try {
          List<String> active = new ArrayList<>();
          for (String sensorName : sensorNames) {
            if (enabled.getOrDefault(sensorName, true)) {
              active.add(sensorName);
            }
          }
          if (active.isEmpty()) {
            return;
          }

          String sensor = active.get(random.nextInt(active.size()));
          int sensorIndex = Arrays.asList(sensorNames).indexOf(sensor);
          String key = sensorKeys[sensorIndex] + "-sensor-" + random.nextInt(simKeys);
          int action = random.nextInt(100);

          if (action < simReads) {
            get(key);
            simulationReads++;
          } else if (action<simReads+simDeletes) {
            delete(key);
            simulationWrites++;
          } else {
            String label = sensor + " value="
              + String.format(Locale.ROOT, "%.2f", random.nextInt(10000) / 100.0);
            String filler = "x".repeat(Math.max(0, simPayload - label.length()));
            String payload = "{\"value\":\"" + label + "\",\"filler\":\"" + filler + "\"}";
            put(key, payload);
            simulationWrites++;
          }
        } catch (Exception e) {
          simulationError = e.getMessage();simulationRunning = false;stop();
        }
      }, 0, Math.max(1, 100000L/simSpeed), TimeUnit.MILLISECONDS);
    }

    void stop() {
      simulationRunning = false;
      if (simulator != null) {
        simulator.shutdownNow();
        simulator = null;
      }
    }
  }

  static void respond(HttpExchange exchange, int status, Object value) throws IOException {
    byte[] responseBody = json(value).getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
    exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
    exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    exchange.sendResponseHeaders(status, responseBody.length);

    try (OutputStream output = exchange.getResponseBody()) {
      output.write(responseBody);
    }
  }

  static Map<String, Object> body(HttpExchange exchange) throws IOException {
    byte[] requestBody = exchange.getRequestBody().readAllBytes();
    if (requestBody.length == 0) {
      return new HashMap<>();
    }
    return JSON.readValue(requestBody, new TypeReference<>() {});
  }

  static String query(HttpExchange exchange, String requestedKey) {
    String rawQuery = exchange.getRequestURI().getRawQuery();
    if (rawQuery == null || rawQuery.isBlank()) {
      return "";
    }

    for (String parameter : rawQuery.split("&")) {
      String[] pair = parameter.split("=", 2);
      if (pair.length != 2) {
        continue;
      }

      String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
      if (name.equals(requestedKey)) {
        return URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
      }
    }
    return "";
  }

  static Object workload(Engine engine, Map<String, Object> request, boolean benchmark)
    throws IOException {
    int operations = Math.max(0, Math.min(100000, integer(request, "operations", 1000)));
    int readDefault = benchmark ? 70 : 50;
    int readRatio = Math.max(0, Math.min(100, integer(request, "readRatio", readDefault)));
    int deleteRatio = benchmark
      ? 0
      : Math.max(0, Math.min(100 - readRatio, integer(request, "deleteRatio", 20)));
    int keySpace = Math.max(1, integer(request, "keySpace", 1000));
    int payloadSize = Math.max(1, Math.min(1048576, integer(request, "payloadSize", 100)));
    int crashAt = Math.max(0, Math.min(operations, integer(request, "crashAt", 0)));

    int reads = 0;
    int writes = 0;
    int deletes = 0;
    Random random = new Random(42);

    for (int operation = 0; operation < operations; operation++) {
      String prefix = benchmark ? "bench-" : "sim-";
      String key = prefix + random.nextInt(keySpace);
      int action = random.nextInt(100);

      if (action < readRatio) {
        engine.get(key);
        reads++;
      } else if (action < readRatio + deleteRatio) {
        engine.delete(key);
        deletes++;
      } else {
        engine.put(key, "x".repeat(payloadSize));
        writes++;
      }

      if (benchmark && crashAt > 0 && operation + 1 == crashAt) {
        engine.crash();
      }
    }

    if (benchmark) {
      return map(
        "operations", operations,
        "reads", reads,
        "writes", writes,
        "crashRecovered", crashAt > 0
      );
    }
    return map(
      "operations", operations,
      "reads", reads,
      "writes", writes,
      "deletes", deletes,
      "throughput", operations
    );
  }

  /** Routes one HTTP request and serializes a JSON response. */
  static void route(HttpExchange exchange, Engine engine) {
    long startedAt = System.nanoTime();
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getPath();
    int status = 200;

    try {
      if (method.equals("OPTIONS")) {
        respond(exchange, 200, Map.of());
        return;
      }
      if (method.equals("GET") && path.equals("/health")) {
        respond(exchange, 200, map("ok", true));
        return;
      }

      String key = query(exchange, "key");
      Object result;
      switch (method + " " + path) {
        case "GET /api/status", "GET /api/simulation" -> result = engine.status();
        case "GET /api/metrics" -> result = engine.metrics();
        case "GET /api/wal" -> result = engine.walView();
        case "GET /api/sstables" -> result = engine.tableList();
        case "GET /api/config" -> result = engine.configuration();
        case "GET /api/get" -> {
          String value = engine.value(key);
          engine.get(key);
          result = value == null
            ? map("found", false, "key", key)
            : map("found", true, "key", key, "value", value);
        }
        case "GET /api/get-trace" -> result = engine.trace(key);
        case "GET /api/sstable-detail" -> result = engine.detail(query(exchange, "name"), key);
        case "POST /api/put" -> {
          Map<String, Object> request = body(exchange);
          String putKey = String.valueOf(request.getOrDefault("key", ""));
          String value = String.valueOf(request.getOrDefault("value", ""));
          engine.put(putKey, value);
          result = map("ok", true, "sequence", engine.sequence, "key", putKey);
        }
        case "POST /api/delete" -> {
          String deleteKey = String.valueOf(body(exchange).getOrDefault("key", ""));
          engine.delete(deleteKey);
          result = map("ok", true, "tombstone", true, "sequence", engine.sequence, "key", deleteKey);
        }
        case "POST /api/compact" -> result = engine.compactResult();
        case "POST /api/crash" -> result = engine.crash();
        case "POST /api/clear-all" -> {
          engine.clear();
          result = map("ok", true, "cleared", true);
        }
        case "POST /api/simulate" -> result = workload(engine, body(exchange), false);
        case "POST /api/benchmark" -> result = workload(engine, body(exchange), true);
        case "POST /api/config" -> {
          engine.saveConfig(body(exchange));
          result = map("ok", true);
        }
        case "POST /api/simulation/start" -> {
          engine.startSimulation(body(exchange));
          result = map("ok", true);
        }
        case "POST /api/simulation/stop" -> {
          engine.stop();
          result = map("ok", true);
        }
        case "POST /api/simulation/reset" -> {
          engine.stop();
          engine.simulationWrites = 0;
          engine.simulationReads = 0;
          engine.simulationError = "";
          result = map("ok", true);
        }
        default -> {
          status = 404;
          result = map("error", "not found");
        }
      }

      respond(exchange, status, result);
    } catch (Exception error) {
      try {
        String message = Optional.ofNullable(error.getMessage()).orElse("internal error");
        respond(exchange, 500, map("error", message));
      } catch (Exception ignored) {
        // The client may have disconnected before the error response was sent.
      }

      long durationMicros = (System.nanoTime() - startedAt) / 1000;
      System.err.println(json(map(
        "event", "http_request",
        "method", method,
        "path", path,
        "status", 500,
        "error", String.valueOf(error.getMessage()),
        "duration_us", durationMicros
      )));
    } finally {
      exchange.close();
    }
  }

  public static void main(String[] args) throws Exception {
    int port = Integer.parseInt(env("LSM_PORT", "8080"));
    String bindAddress = env("LSM_BIND_ADDRESS", "127.0.0.1");
    Path dataDirectory = Path.of(env("LSM_DATA_DIR", "data"));
    Engine engine = new Engine(dataDirectory);

    HttpServer server = HttpServer.create(
      new InetSocketAddress(InetAddress.getByName(bindAddress), port),
      256
    );
    int workerCount = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    server.setExecutor(Executors.newFixedThreadPool(workerCount));
    server.createContext("/", exchange -> route(exchange, engine));

    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      engine.stop();
      server.stop(2);
      if (engine.s3 != null) {
        engine.s3.close();
      }
    }));

    System.out.println(json(map(
      "event", "server_started",
      "address", bindAddress + ":" + port,
      "s3_enabled", engine.s3Enabled()
    )));
    server.start();
  }
}
