package com.indexdata.reservoir.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.indexdata.reservoir.module.ModuleExecutable;
import com.indexdata.reservoir.server.entity.GlobalRecord;
import com.indexdata.reservoir.server.metrics.IngestMetricsNop;
import com.indexdata.reservoir.util.SourceId;
import io.vertx.core.Future;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Randomized test of live ingest and deletes running concurrently with batched pool
 * initialization on overlapping match keys.
 *
 * <p>Clusters never split, so the expected grouping depends on the order of operations and
 * cannot be computed from the final keys alone. The test checks invariants that hold for any
 * interleaving instead: every operation succeeds, every surviving record is in the cluster that
 * holds each of its current keys, and no row points to a missing cluster or record.
 *
 * <p>Each worker uses its own range of match keys, while initialization covers all of them. With
 * shared keys, concurrent live ingests race with each other: one merges a cluster away while
 * another, which looked the cluster up before, still adds a record to it. That race is older
 * than batched initialization and not covered here; STRESS_SHARED_KEYS=true shows it.
 *
 * <p>Set the environment variable STRESS_SEED to repeat a run; the seed is part of every
 * failure message. The operations are repeatable, their interleaving is not. Rounds share the
 * seeded data and stop at the first failed assertion.
 *
 * <p>Other environment variables, all positive integers, scale the run (defaults in brackets):
 * STRESS_ROUNDS (3), STRESS_SEED_RECORDS (1500), STRESS_KEYS (800, at least STRESS_WORKERS),
 * STRESS_WORKERS (8), STRESS_OPS_PER_WORKER (60), STRESS_INIT_BATCH_SIZE (50) and
 * STRESS_HOT_RECORDS (8). Fewer hot records or smaller initialization batches increase
 * contention. For example:
 *
 * <pre>
 * STRESS_SEED=-2152592685859587614 STRESS_ROUNDS=100 \
 *   mvn -B -pl server -am -Dtest=ConcurrencyStressTest -Dsurefire.failIfNoSpecifiedTests=false test
 * </pre>
 *
 * <p>TestBase enables PostgreSQL lock-wait logging and saves the server log to
 * target/postgresql-logs; a deadlock report there names the statements of every participant.
 */
@RunWith(VertxUnitRunner.class)
public class ConcurrencyStressTest extends TestBase {
  private static final int SEED_RECORDS = positiveEnv("STRESS_SEED_RECORDS", 1500);
  private static final int KEYS = positiveEnv("STRESS_KEYS", 800);
  private static final int WORKERS = positiveEnv("STRESS_WORKERS", 8);
  private static final int OPS_PER_WORKER = positiveEnv("STRESS_OPS_PER_WORKER", 60);
  private static final int ROUNDS = positiveEnv("STRESS_ROUNDS", 3);
  private static final int INIT_BATCH_SIZE = positiveEnv("STRESS_INIT_BATCH_SIZE", 50);
  private static final int HOT_RECORDS = positiveEnv("STRESS_HOT_RECORDS", 8);

  private Storage storage;
  private String source;
  private String pool;
  private IngestMatcher matcher;

  private static int positiveEnv(String name, int defaultValue) {
    String value = System.getenv(name);
    int result = value == null ? defaultValue : Integer.parseInt(value);
    if (result < 1) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    return result;
  }

  private static String failureDetails(Throwable error) {
    StringBuilder result = new StringBuilder(error.toString());
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof PgException pg) {
        result.append(" ").append(new JsonObject()
            .put("sqlState", pg.getSqlState()).put("severity", pg.getSeverity())
            .put("message", pg.getErrorMessage()).put("detail", pg.getDetail())
            .put("hint", pg.getHint()).put("where", pg.getWhere())
            .put("position", pg.getPosition()).put("internalQuery", pg.getInternalQuery())
            .put("internalPosition", pg.getInternalPosition()).put("schema", pg.getSchema())
            .put("table", pg.getTable()).put("column", pg.getColumn())
            .put("dataType", pg.getDataType()).put("constraint", pg.getConstraint())
            .put("file", pg.getFile()).put("line", pg.getLine())
            .put("routine", pg.getRoutine()).encode());
      }
    }
    return result.toString();
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(120, TimeUnit.SECONDS);
  }

  @Before
  public void setUp() throws Exception {
    storage = new Storage(vertx, TENANT_1, HttpMethod.POST);
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    source = "STRESS-" + suffix.toUpperCase();
    pool = "stress-" + suffix;
    await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().poolConfig()
        + " (id) VALUES ($1)").execute(Tuple.of(pool)));
    matcher = payloadKeysMatcher(pool);
  }

  @After
  public void tearDown() throws Exception {
    await(storage.db().pool().preparedQuery("DELETE FROM " + storage.db().tables().poolConfig()
        + " WHERE id = $1").execute(Tuple.of(pool)));
    await(storage.db().pool().preparedQuery("DELETE FROM "
        + storage.db().tables().globalRecords() + " WHERE source_id = $1")
        .execute(Tuple.of(source)));
  }

  /** Match keys are the strings in the payload's "keys" array. */
  private IngestMatcher payloadKeysMatcher(String poolId) {
    IngestMatcher result = new IngestMatcher();
    result.poolId = poolId;
    result.onlyPayload = true;
    result.moduleExecutables = new ModuleExecutable[] {
        new ModuleExecutable(null, null, vertx) {
          @Override
          public Future<Collection<String>> executeAsCollection(JsonObject input) {
            List<String> keys = new ArrayList<>();
            JsonArray array = input.getJsonArray("keys");
            if (array != null) {
              array.forEach(k -> keys.add((String) k));
            }
            return Future.succeededFuture(keys);
          }
        }
    };
    return result;
  }

  /** Random keys: mostly one or two from a shared space, sometimes none or the empty string. */
  private static JsonArray randomKeys(Random random, int partition) {
    double r = random.nextDouble();
    JsonArray keys = new JsonArray();
    if (r < 0.08) {
      return keys;
    }
    if (r < 0.11) {
      return keys.add("");
    }
    int perPartition = KEYS / WORKERS;
    keys.add("k" + partition + "-" + random.nextInt(perPartition));
    if (r > 0.6) {
      keys.add("k" + partition + "-" + random.nextInt(perPartition));
    }
    return keys;
  }

  /** Each worker's own key range, or all workers sharing one with STRESS_SHARED_KEYS=true. */
  private static int partition(int worker) {
    return "true".equals(System.getenv("STRESS_SHARED_KEYS")) ? 0 : worker;
  }

  private Future<Void> ingest(String localId, JsonArray keys) {
    JsonObject record = new JsonObject().put("localId", localId)
        .put("payload", new JsonObject().put("keys", keys));
    return storage.ingest().ingest(new SourceId(source), 1, record, List.of(matcher),
        new IngestMetricsNop()).mapEmpty();
  }

  /** One live operation, described for failure messages. */
  private record Op(String description, Supplier<Future<Void>> run) { }

  /**
   * Half of the operations go to a few hot local ids, so that updates, inserts and deletes of
   * the same record overlap often. They do not exist at the start.
   */
  private static String target(Random random, List<String> localIds) {
    return random.nextBoolean() ? "h" + random.nextInt(HOT_RECORDS)
        : localIds.get(random.nextInt(localIds.size()));
  }

  private Op randomOp(Random random, int worker, int index, List<String> localIds) {
    String existing = target(random, localIds);
    double r = random.nextDouble();
    if (r < 0.45) {
      JsonArray keys = randomKeys(random, partition(worker));
      return new Op("update " + existing + " " + keys, () -> ingest(existing, keys));
    }
    if (r < 0.65) {
      String fresh = "w" + worker + "-" + index;
      JsonArray keys = randomKeys(random, partition(worker));
      return new Op("insert " + fresh + " " + keys, () -> ingest(fresh, keys));
    }
    if (r < 0.8) {
      return new Op("delete " + existing,
          () -> storage.ingest().delete(existing, new SourceId(source), 1));
    }
    List<String> targets = new ArrayList<>();
    int count = 1 + random.nextInt(3);
    for (int i = 0; i < count; i++) {
      targets.add("localId = " + target(random, localIds));
    }
    String query = "(" + String.join(" or ", targets) + ") and sourceId = " + source;
    return new Op("deleteByCql " + query, () -> storage.ingest().deleteByCql(
        ParsedCql.parseWithSourceVersionNegation(
            ReservoirService.createDefinitionGlobalRecords(), query)));
  }

  /** Run ops one after another; collect failures instead of stopping. */
  private Future<Void> runWorker(List<Op> ops, List<String> failures, String context) {
    Future<Void> future = Future.succeededFuture();
    for (Op op : ops) {
      future = future.compose(_ -> op.run().get()
          .recover(e -> {
            log.error(context + " " + op.description() + ": " + failureDetails(e), e);
            synchronized (failures) {
              failures.add(op.description() + ": " + failureDetails(e));
            }
            return Future.succeededFuture();
          }));
    }
    return future;
  }

  /** Initialize the pool batch by batch from the start, as a pool initialization job does. */
  private Future<Integer> initialize(UUID checkpoint, int done) {
    return storage.db().withTransaction(conn -> PoolInitializationService.initializeBatch(
            conn, storage.globalRecords(), storage.clustering(), matcher,
            new IngestMetricsNop(), checkpoint))
        .compose(records -> {
          if (records.isEmpty()) {
            return Future.succeededFuture(done);
          }
          GlobalRecord last = records.getLast();
          return initialize(last.id(), done + records.size());
        });
  }

  private void seed(Random random, List<String> localIds) throws Exception {
    List<UUID> ids = new ArrayList<>();
    List<String> locals = new ArrayList<>();
    List<JsonObject> payloads = new ArrayList<>();
    for (int i = 0; i < SEED_RECORDS; i++) {
      ids.add(UUID.randomUUID());
      locals.add("s" + i);
      payloads.add(new JsonObject().put("keys", randomKeys(random, i % WORKERS)));
    }
    await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().globalRecords()
            + " (id, local_id, source_id, payload)"
            + " SELECT id, l, $3, p FROM unnest($1::uuid[], $2::text[], $4::jsonb[]) AS t(id, l, p)")
        .execute(Tuple.tuple().addArrayOfUUID(ids.toArray(UUID[]::new))
            .addArrayOfString(locals.toArray(String[]::new)).addString(source)
            .addArrayOfJsonObject(payloads.toArray(JsonObject[]::new))));
    localIds.addAll(locals);
  }

  @Test
  public void liveIngestAndDeletesDuringInitialization() throws Exception {
    String seedValue = System.getenv("STRESS_SEED");
    long seed = seedValue == null ? new Random().nextLong() : Long.parseLong(seedValue);
    String context = "STRESS_SEED=" + seed;
    if (KEYS < WORKERS) {
      throw new IllegalArgumentException("STRESS_KEYS must be at least STRESS_WORKERS");
    }
    log.info("ConcurrencyStressTest {} STRESS_ROUNDS={} STRESS_SEED_RECORDS={} STRESS_KEYS={}"
            + " STRESS_WORKERS={} STRESS_OPS_PER_WORKER={} STRESS_INIT_BATCH_SIZE={}"
            + " STRESS_HOT_RECORDS={} STRESS_SHARED_KEYS={}",
        context, ROUNDS, SEED_RECORDS, KEYS, WORKERS, OPS_PER_WORKER, INIT_BATCH_SIZE,
        HOT_RECORDS, "true".equals(System.getenv("STRESS_SHARED_KEYS")));
    Random random = new Random(seed);
    List<String> localIds = new ArrayList<>();
    seed(random, localIds);
    int saved = PoolInitializationService.batchSize;
    PoolInitializationService.batchSize = INIT_BATCH_SIZE;
    try {
      for (int round = 0; round < ROUNDS; round++) {
        String where = context + " round " + round;
        log.info("{} starting", where);
        List<List<Op>> workers = new ArrayList<>();
        for (int w = 0; w < WORKERS; w++) {
          List<Op> ops = new ArrayList<>();
          for (int i = 0; i < OPS_PER_WORKER; i++) {
            ops.add(randomOp(random, w, round * OPS_PER_WORKER + i, localIds));
          }
          workers.add(ops);
        }
        // later rounds may update records inserted by earlier rounds
        for (int w = 0; w < WORKERS; w++) {
          for (int i = 0; i < OPS_PER_WORKER; i++) {
            localIds.add("w" + w + "-" + (round * OPS_PER_WORKER + i));
          }
        }
        List<String> failures = new ArrayList<>();
        List<Future<?>> running = new ArrayList<>();
        Future<Integer> init = initialize(null, 0)
            .onFailure(e -> log.error(where + " initialization: " + failureDetails(e), e));
        running.add(init);
        for (int w = 0; w < workers.size(); w++) {
          running.add(runWorker(workers.get(w), failures, where + " worker " + w));
        }
        // failures are checked below, with the seed in the message
        await(Future.join(running).otherwiseEmpty());
        assertTrue(where + ": initialization failed: " + init.cause(), init.succeeded());
        assertEquals(where + ": failed operations " + failures, List.of(), failures);
        assertEquals(where, List.of(), violations());
      }
    } finally {
      PoolInitializationService.batchSize = saved;
    }
  }

  /** Invariants that hold for any interleaving of the operations. */
  private List<String> violations() throws Exception {
    List<String> result = new ArrayList<>();
    Map<UUID, Set<String>> recordKeys = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT id, payload FROM "
        + storage.db().tables().globalRecords() + " WHERE source_id = $1")
        .execute(Tuple.of(source)))) {
      Set<String> keys = new HashSet<>();
      JsonArray array = row.getJsonObject("payload").getJsonArray("keys");
      array.forEach(k -> keys.add((String) k));
      recordKeys.put(row.getUUID("id"), keys);
    }
    Map<UUID, List<UUID>> clustersOfRecord = new HashMap<>();
    Map<UUID, Set<UUID>> recordsOfCluster = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT record_id, cluster_id FROM "
        + storage.db().tables().clusterRecords() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(pool)))) {
      UUID recordId = row.getUUID("record_id");
      UUID clusterId = row.getUUID("cluster_id");
      clustersOfRecord.computeIfAbsent(recordId, _ -> new ArrayList<>()).add(clusterId);
      recordsOfCluster.computeIfAbsent(clusterId, _ -> new HashSet<>()).add(recordId);
      if (!recordKeys.containsKey(recordId)) {
        result.add("cluster_records row for missing record " + recordId);
      }
    }
    Map<String, UUID> clusterOfValue = new HashMap<>();
    Set<UUID> clustersWithValues = new HashSet<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT match_value, cluster_id FROM "
        + storage.db().tables().clusterValues() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(pool)))) {
      clusterOfValue.put(row.getString("match_value"), row.getUUID("cluster_id"));
      clustersWithValues.add(row.getUUID("cluster_id"));
    }
    for (Map.Entry<UUID, Set<String>> entry : recordKeys.entrySet()) {
      UUID recordId = entry.getKey();
      Set<String> keys = entry.getValue();
      List<UUID> clusters = clustersOfRecord.getOrDefault(recordId, List.of());
      if (keys.isEmpty()) {
        if (!clusters.isEmpty()) {
          result.add("record " + recordId + " without keys is in cluster " + clusters);
        }
        continue;
      }
      if (clusters.size() != 1) {
        result.add("record " + recordId + " with keys " + keys + " is in clusters " + clusters);
        continue;
      }
      UUID cluster = clusters.getFirst();
      if (keys.contains("")) {
        if (clustersWithValues.contains(cluster)
            || recordsOfCluster.get(cluster).size() != 1) {
          result.add("record " + recordId + " with an empty key shares cluster " + cluster);
        }
        continue;
      }
      for (String key : keys) {
        UUID owner = clusterOfValue.get(key);
        if (!cluster.equals(owner)) {
          result.add("record " + recordId + " is in cluster " + cluster + " but its key "
              + key + " is in cluster " + owner);
        }
      }
    }
    for (String table : List.of(storage.db().tables().clusterRecords(),
        storage.db().tables().clusterValues())) {
      long orphans = await(storage.db().pool().preparedQuery("SELECT count(*) FROM " + table
              + " AS t WHERE t.match_key_config_id = $1 AND NOT EXISTS (SELECT 1 FROM "
              + storage.db().tables().clusterMeta() + " AS m WHERE m.cluster_id = t.cluster_id)")
          .execute(Tuple.of(pool))).iterator().next().getLong(0);
      if (orphans != 0) {
        result.add(orphans + " rows in " + table + " without cluster_meta");
      }
    }
    if (result.size() > 20) {
      int more = result.size() - 20;
      result = new ArrayList<>(result.subList(0, 20));
      result.add("and " + more + " more");
    }
    return result;
  }
}
