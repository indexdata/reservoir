package com.indexdata.reservoir.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.indexdata.reservoir.module.ModuleExecutable;
import com.indexdata.reservoir.server.ClusteringService.RecordKeys;
import com.indexdata.reservoir.server.entity.IngestOutcome;
import com.indexdata.reservoir.server.metrics.IngestMetricsNop;
import com.indexdata.reservoir.util.SourceId;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Batched cluster assignment must give the same clusters as one-by-one assignment, and the pool
 * lock must keep batches and live ingest apart.
 */
@RunWith(VertxUnitRunner.class)
public class BatchClusteringTest extends TestBase {
  private Storage storage;
  private String source;
  private String single;
  private String batched;

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
  }

  @Before
  public void setUp() throws Exception {
    storage = new Storage(vertx, TENANT_1, HttpMethod.POST);
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    source = "BATCH-" + suffix.toUpperCase();
    single = "single-" + suffix;
    batched = "batched-" + suffix;
    for (String p : List.of(single, batched)) {
      await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().poolConfig()
          + " (id) VALUES ($1)").execute(Tuple.of(p)));
    }
  }

  @After
  public void tearDown() throws Exception {
    for (String p : List.of(single, batched)) {
      await(storage.db().pool().preparedQuery("DELETE FROM " + storage.db().tables().poolConfig()
          + " WHERE id = $1").execute(Tuple.of(p)));
    }
    await(storage.db().pool().preparedQuery("DELETE FROM "
        + storage.db().tables().globalRecords() + " WHERE source_id = $1")
        .execute(Tuple.of(source)));
  }

  private List<UUID> records(int count) throws Exception {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      UUID id = UUID.randomUUID();
      await(storage.db().pool().preparedQuery("INSERT INTO "
              + storage.db().tables().globalRecords()
              + " (id, local_id, source_id, payload) VALUES ($1, $2, $3, '{}'::jsonb)")
          .execute(Tuple.of(id, "r" + i, source)));
      ids.add(id);
    }
    return ids;
  }

  private void assignOneByOne(List<RecordKeys> batch) throws Exception {
    await(storage.db().withTransaction(conn -> {
      Future<Void> future = Future.succeededFuture();
      for (RecordKeys rec : batch) {
        future = future.compose(_ -> storage.clustering().assign(conn, rec.recordId(),
            ClusteringCharacterizationTest.keys(single, rec.keys().toArray(String[]::new))));
      }
      return future;
    }));
  }

  private Future<Void> lockedBatch(SqlConnection conn, List<RecordKeys> batch) {
    return storage.clustering().lockPoolForBatch(conn, batched)
        .compose(_ -> storage.clustering().assignBatch(conn, batched, batch));
  }

  private void assignBatch(List<RecordKeys> batch) throws Exception {
    await(storage.db().withTransaction(conn -> lockedBatch(conn, batch)));
  }

  /** Clusters that hold records or values, as (record ids, match values) pairs. */
  private Set<List<Set<?>>> snapshot(String poolId) throws Exception {
    Map<UUID, Set<UUID>> recs = new HashMap<>();
    Map<UUID, Set<String>> vals = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, record_id FROM "
        + storage.db().tables().clusterRecords() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(poolId)))) {
      recs.computeIfAbsent(row.getUUID("cluster_id"), _ -> new HashSet<>())
          .add(row.getUUID("record_id"));
    }
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, match_value FROM "
        + storage.db().tables().clusterValues() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(poolId)))) {
      vals.computeIfAbsent(row.getUUID("cluster_id"), _ -> new HashSet<>())
          .add(row.getString("match_value"));
    }
    Set<UUID> ids = new HashSet<>(recs.keySet());
    ids.addAll(vals.keySet());
    Set<List<Set<?>>> result = new HashSet<>();
    for (UUID id : ids) {
      result.add(List.of(recs.getOrDefault(id, Set.of()), vals.getOrDefault(id, Set.of())));
    }
    return result;
  }

  private void assertSameClusters() throws Exception {
    assertEquals(snapshot(single), snapshot(batched));
    // every record and value row points to an existing cluster_meta row
    for (String table : List.of(storage.db().tables().clusterRecords(),
        storage.db().tables().clusterValues())) {
      long orphans = await(storage.db().pool().preparedQuery("SELECT count(*) FROM " + table
              + " AS t WHERE t.match_key_config_id = $1 AND NOT EXISTS (SELECT 1 FROM "
              + storage.db().tables().clusterMeta() + " AS m WHERE m.cluster_id = t.cluster_id)")
          .execute(Tuple.of(batched))).iterator().next().getLong(0);
      assertEquals(table, 0L, orphans);
    }
  }

  private static RecordKeys rec(UUID id, String... keys) {
    return new RecordKeys(id, new LinkedHashSet<>(List.of(keys)));
  }

  private void both(List<RecordKeys> batch) throws Exception {
    assignOneByOne(batch);
    assignBatch(batch);
  }

  @Test
  public void handPickedCases() throws Exception {
    List<UUID> r = records(10);
    // first batch: shared new key, chain of new clusters, empty key, no keys
    both(List.of(
        rec(r.get(0), "a"), rec(r.get(1), "b"), rec(r.get(2), "c"),
        rec(r.get(3), "a", "b"), rec(r.get(4), "d"), rec(r.get(5), "x", ""),
        rec(r.get(6)), rec(r.get(7), "e"), rec(r.get(8), "e", "f")));
    assertSameClusters();
    // second batch: link existing clusters, chain across batches, moves, removals, re-ingest
    both(List.of(
        rec(r.get(9), "c", "d", "f"), rec(r.get(0), "g"), rec(r.get(1)),
        rec(r.get(5), "x", ""), rec(r.get(6), "a"), rec(r.get(2), "c")));
    assertSameClusters();
    // third batch: records whose keys hit stale values left by moves
    both(List.of(rec(r.get(7), "a", "g"), rec(r.get(3), "e")));
    assertSameClusters();
  }

  @Test
  public void randomBatchesMatchOneByOne() throws Exception {
    Random random = new Random(4711);
    List<UUID> r = records(60);
    for (int round = 0; round < 8; round++) {
      List<UUID> shuffled = new ArrayList<>(r);
      java.util.Collections.shuffle(shuffled, random);
      List<RecordKeys> batch = new ArrayList<>();
      for (UUID id : shuffled.subList(0, 10 + random.nextInt(40))) {
        int n = random.nextInt(4);
        Set<String> keys = new LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
          keys.add(random.nextInt(50) == 0 ? "" : "k" + random.nextInt(40));
        }
        batch.add(new RecordKeys(id, keys));
      }
      both(batch);
      assertSameClusters();
    }
  }

  @Test
  public void batchSkipsMetaForClustersMergedWithinTheBatch() throws Exception {
    List<UUID> r = records(3);
    assignBatch(List.of(rec(r.get(0), "a"), rec(r.get(1), "b"), rec(r.get(2), "a", "b")));
    long metas = await(storage.db().pool().preparedQuery("SELECT count(*) FROM "
            + storage.db().tables().clusterMeta() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(batched))).iterator().next().getLong(0);
    assertEquals(1L, metas);
  }

  private Map<UUID, LocalDateTime> datestamps() throws Exception {
    Map<UUID, LocalDateTime> result = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, datestamp FROM "
        + storage.db().tables().clusterMeta() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(batched)))) {
      result.put(row.getUUID("cluster_id"), row.getLocalDateTime("datestamp"));
    }
    return result;
  }

  private UUID clusterOf(UUID recordId) throws Exception {
    return await(storage.db().pool().preparedQuery("SELECT cluster_id FROM "
            + storage.db().tables().clusterRecords()
            + " WHERE match_key_config_id = $1 AND record_id = $2")
        .execute(Tuple.of(batched, recordId))).iterator().next().getUUID("cluster_id");
  }

  @Test
  public void batchBumpsDatestampsForOaiHarvesting() throws Exception {
    List<UUID> r = records(6);
    assignBatch(List.of(rec(r.get(0), "a"), rec(r.get(1), "b"), rec(r.get(2), "c"),
        rec(r.get(3), "e")));
    UUID a = clusterOf(r.get(0));
    UUID b = clusterOf(r.get(1));
    UUID c = clusterOf(r.get(2));
    UUID e = clusterOf(r.get(3));
    Map<UUID, LocalDateTime> before = datestamps();
    // datestamps have microsecond resolution; keep the batches apart
    Thread.sleep(5);
    // r4 links a and b (one of them is merged away), r2 loses its keys, r5 makes a new cluster
    assignBatch(List.of(rec(r.get(4), "a", "b"), rec(r.get(2)), rec(r.get(5), "d")));
    Map<UUID, LocalDateTime> after = datestamps();
    // merged clusters, including the merged-away tombstone, and the cluster r2 left are bumped
    for (UUID id : List.of(a, b, c)) {
      assertTrue(after.get(id).isAfter(before.get(id)));
    }
    // the merged-away cluster keeps its cluster_meta row (OAI deletion marker)
    assertTrue(after.keySet().containsAll(List.of(a, b, c, e)));
    // an untouched cluster keeps its datestamp
    assertEquals(before.get(e), after.get(e));
    // the new cluster has a datestamp from this batch
    UUID d = clusterOf(r.get(5));
    assertTrue(after.get(d).isAfter(before.get(a)));
  }

  @Test
  public void exclusiveBatchLockBlocksLiveIngestButSharedLocksDoNot() throws Exception {
    List<UUID> r = records(3);
    // two live ingest transactions on the same pool run concurrently
    Promise<Void> holdShared = Promise.promise();
    Promise<Void> sharedTaken = Promise.promise();
    Future<Void> first = storage.db().withTransaction(conn -> storage.clustering()
        .assign(conn, r.get(0), ClusteringCharacterizationTest.keys(batched, "a"))
        .onSuccess(_ -> sharedTaken.complete())
        .compose(_ -> holdShared.future()));
    await(sharedTaken.future());
    await(storage.db().withTransaction(conn -> storage.clustering()
        .assign(conn, r.get(1), ClusteringCharacterizationTest.keys(batched, "b"))));
    // a batch waits for the open live transaction
    Future<Void> batch = storage.db().withTransaction(conn ->
        lockedBatch(conn, List.of(rec(r.get(2), "a", "b"))));
    Thread.sleep(300);
    assertFalse(batch.isComplete());
    holdShared.complete();
    await(first);
    await(batch);
    // and live ingest waits for an open batch
    Promise<Void> holdBatch = Promise.promise();
    Promise<Void> batchTaken = Promise.promise();
    Future<Void> openBatch = storage.db().withTransaction(conn -> lockedBatch(conn, List.of(rec(r.get(0), "a")))
        .onSuccess(_ -> batchTaken.complete())
        .compose(_ -> holdBatch.future()));
    await(batchTaken.future());
    Future<Void> live = storage.db().withTransaction(conn -> storage.clustering()
        .assign(conn, r.get(1), ClusteringCharacterizationTest.keys(batched, "b")));
    Thread.sleep(300);
    assertFalse(live.isComplete());
    holdBatch.complete();
    await(openBatch);
    await(live);
    assertTrue(live.succeeded());
  }

  private Future<IngestOutcome> ingest(String localId, String poolId) {
    IngestMatcher matcher = new IngestMatcher();
    matcher.poolId = poolId;
    JsonObject record = new JsonObject().put("localId", localId).put("payload", new JsonObject());
    return storage.ingest().ingest(new SourceId(source), 1, record, List.of(matcher),
        new IngestMetricsNop());
  }

  @Test
  public void liveIngestTakesPoolLockInRecordUpsert() throws Exception {
    List<UUID> r = records(1);
    Promise<Void> holdBatch = Promise.promise();
    Promise<Void> batchTaken = Promise.promise();
    Future<Void> openBatch = storage.db().withTransaction(conn -> lockedBatch(conn, List.of(rec(r.get(0), "a")))
        .onSuccess(_ -> batchTaken.complete())
        .compose(_ -> holdBatch.future()));
    await(batchTaken.future());
    Future<IngestOutcome> live;
    try {
      // ingest into another pool is not blocked by the batch
      assertEquals(IngestOutcome.INSERTED, await(ingest("other", single)));
      // ingest into the batch's pool waits until the batch commits
      live = ingest("live", batched);
      Thread.sleep(300);
      assertFalse(live.isComplete());
    } finally {
      holdBatch.complete();
    }
    await(openBatch);
    assertEquals(IngestOutcome.INSERTED, await(live));
  }

  /** A matcher for the batched pool whose only key is the payload's "key" field. */
  private IngestMatcher payloadKeyMatcher() {
    IngestMatcher matcher = new IngestMatcher();
    matcher.poolId = batched;
    matcher.onlyPayload = true;
    matcher.moduleExecutables = new ModuleExecutable[] {
        new ModuleExecutable(null, null, vertx) {
          @Override
          public Future<Collection<String>> executeAsCollection(JsonObject input) {
            String key = input.getString("key");
            return Future.succeededFuture(key == null ? List.of() : List.of(key));
          }
        }
    };
    return matcher;
  }

  private UUID record(String localId, String key) throws Exception {
    UUID id = UUID.randomUUID();
    await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().globalRecords()
            + " (id, local_id, source_id, payload) VALUES ($1, $2, $3, $4)")
        .execute(Tuple.of(id, localId, source, new JsonObject().put("key", key))));
    return id;
  }

  /** Initialize the batched pool in one batch, as a pool initialization job does. */
  private Future<Void> initialize() {
    int saved = PoolInitializationService.batchSize;
    PoolInitializationService.batchSize = Integer.MAX_VALUE;
    return storage.db().withTransaction(conn ->
            PoolInitializationService.initializeBatch(conn, storage.globalRecords(),
                storage.clustering(), payloadKeyMatcher(), new IngestMetricsNop(), null))
        .onComplete(_ -> PoolInitializationService.batchSize = saved)
        .mapEmpty();
  }

  private String valueOf(UUID recordId) throws Exception {
    var rows = await(storage.db().pool().preparedQuery("SELECT v.match_value FROM "
            + storage.db().tables().clusterRecords() + " AS r JOIN "
            + storage.db().tables().clusterValues() + " AS v USING (cluster_id)"
            + " WHERE r.match_key_config_id = $1 AND r.record_id = $2")
        .execute(Tuple.of(batched, recordId)));
    return rows.size() == 0 ? null : rows.iterator().next().getString(0);
  }

  @Test
  public void initializationReadsRecordsOnlyAfterLiveIngestCommits() throws Exception {
    UUID id = record("moved", "A");
    // live ingest changes the record's key from A to B and is still open when the batch starts
    Promise<Void> holdLive = Promise.promise();
    Promise<Void> liveWritten = Promise.promise();
    Future<Void> live = storage.db().withTransaction(conn -> storage.clustering()
        .assign(conn, id, ClusteringCharacterizationTest.keys(batched, "B"))
        .compose(_ -> conn.preparedQuery("UPDATE " + storage.db().tables().globalRecords()
                + " SET payload = $1 WHERE id = $2")
            .execute(Tuple.of(new JsonObject().put("key", "B"), id)))
        .onSuccess(_ -> liveWritten.complete())
        .compose(_ -> holdLive.future()));
    await(liveWritten.future());
    Future<Void> batch;
    try {
      batch = initialize();
      Thread.sleep(300);
      assertFalse(batch.isComplete());
    } finally {
      holdLive.complete();
    }
    await(live);
    await(batch);
    assertEquals("B", valueOf(id));
  }

  @Test
  public void initializationSkipsRecordDeletedWhileItWaits() throws Exception {
    UUID deleted = record("deleted", "A");
    UUID kept = record("kept", "A");
    // a delete is still open when the batch starts
    Promise<Void> holdDelete = Promise.promise();
    Promise<Void> deleteDone = Promise.promise();
    Future<Void> delete = storage.db().withTransaction(conn -> storage.clusters()
        .lockAllPoolsShared(conn)
        .compose(_ -> conn.preparedQuery("DELETE FROM " + storage.db().tables().globalRecords()
            + " WHERE id = $1").execute(Tuple.of(deleted)))
        .onSuccess(_ -> deleteDone.complete())
        .compose(_ -> holdDelete.future()));
    await(deleteDone.future());
    Future<Void> batch;
    try {
      batch = initialize();
      Thread.sleep(300);
      assertFalse(batch.isComplete());
    } finally {
      holdDelete.complete();
    }
    await(delete);
    await(batch);
    assertEquals("A", valueOf(kept));
    assertNull(valueOf(deleted));
  }

  @Test
  public void deleteWaitsForOpenBatch() throws Exception {
    record("deleted", "A");
    Promise<Void> holdBatch = Promise.promise();
    Promise<Void> batchLocked = Promise.promise();
    Future<Void> openBatch = storage.db().withTransaction(conn -> storage.clustering()
        .lockPoolForBatch(conn, batched)
        .onSuccess(_ -> batchLocked.complete())
        .compose(_ -> holdBatch.future()));
    await(batchLocked.future());
    Future<Void> delete;
    try {
      delete = storage.ingest().delete("deleted", new SourceId(source), 1);
      Thread.sleep(300);
      assertFalse(delete.isComplete());
    } finally {
      holdBatch.complete();
    }
    await(openBatch);
    await(delete);
  }

  @Test
  public void deleteByCqlWaitsForOpenBatch() throws Exception {
    UUID id = record("deleted", "A");
    ParsedCql cql = ParsedCql.parseWithSourceVersionNegation(
        ReservoirService.createDefinitionGlobalRecords(),
        "localId = deleted and sourceId = " + source);
    Promise<Void> holdBatch = Promise.promise();
    Promise<Void> batchLocked = Promise.promise();
    Future<Void> openBatch = storage.db().withTransaction(conn -> storage.clustering()
        .lockPoolForBatch(conn, batched)
        .onSuccess(_ -> batchLocked.complete())
        .compose(_ -> holdBatch.future()));
    await(batchLocked.future());
    Future<Void> delete;
    try {
      delete = storage.ingest().deleteByCql(cql);
      Thread.sleep(300);
      assertFalse(delete.isComplete());
    } finally {
      holdBatch.complete();
    }
    await(openBatch);
    await(delete);
    long left = await(storage.db().pool().preparedQuery("SELECT count(*) FROM "
            + storage.db().tables().globalRecords() + " WHERE id = $1")
        .execute(Tuple.of(id))).iterator().next().getLong(0);
    assertEquals(0L, left);
  }

  @Test
  public void liveIngestTakesPoolLockBeforeRecordRowLock() throws Exception {
    UUID id = record("r", "A");
    Promise<Void> holdBatch = Promise.promise();
    Promise<Void> batchLocked = Promise.promise();
    Future<Void> openBatch = storage.db().withTransaction(conn -> storage.clustering()
        .lockPoolForBatch(conn, batched)
        .onSuccess(_ -> batchLocked.complete())
        .compose(_ -> holdBatch.future()));
    await(batchLocked.future());
    Future<IngestOutcome> live;
    try {
      // the update of r waits for the batch's pool lock ...
      live = ingest("r", batched);
      Thread.sleep(300);
      assertFalse(live.isComplete());
      // ... without holding r's row lock, so a delete of r cannot deadlock with it
      await(storage.db().withTransaction(conn -> conn.preparedQuery("SELECT id FROM "
              + storage.db().tables().globalRecords() + " WHERE id = $1 FOR UPDATE NOWAIT")
          .execute(Tuple.of(id))));
    } finally {
      holdBatch.complete();
    }
    await(openBatch);
    assertEquals(IngestOutcome.UPDATED, await(live));
  }

  /**
   * Ingest locks the global record row, then touches its cluster; a delete overlapping with it
   * must take the row lock before touching the cluster, or the two deadlock.
   */
  private void assertDeleteDuringUpdateDoesNotDeadlock(Supplier<Future<Void>> delete)
      throws Exception {
    UUID id = record("r", "A");
    assignBatch(List.of(rec(id, "a")));
    UUID cluster = clusterOf(id);
    Promise<Void> holdUpdate = Promise.promise();
    Promise<Void> rowLocked = Promise.promise();
    Future<Void> update = storage.db().withTransaction(conn -> conn.preparedQuery("UPDATE "
            + storage.db().tables().globalRecords() + " SET payload = $1 WHERE id = $2")
        .execute(Tuple.of(new JsonObject().put("key", "B"), id))
        .onSuccess(_ -> rowLocked.complete())
        .compose(_ -> holdUpdate.future())
        .compose(_ -> conn.preparedQuery("UPDATE " + storage.db().tables().clusterMeta()
            + " SET datestamp = $1 WHERE cluster_id = $2")
            .execute(Tuple.of(LocalDateTime.now(), cluster)))
        .mapEmpty());
    await(rowLocked.future());
    Future<Void> deleted;
    try {
      deleted = delete.get();
      Thread.sleep(300);
      assertFalse(deleted.isComplete());
    } finally {
      holdUpdate.complete();
    }
    await(update);
    await(deleted);
  }

  @Test
  public void deleteDuringUpdateDoesNotDeadlock() throws Exception {
    assertDeleteDuringUpdateDoesNotDeadlock(() ->
        storage.ingest().delete("r", new SourceId(source), 1));
  }

  /** A replacement committed after the locking query's snapshot was never locked by it. */
  @Test
  public void deleteSkipsReplacementCommittedWhileLocking() throws Exception {
    UUID original = record("r", "A");
    UUID replacement = UUID.randomUUID();
    String records = storage.db().tables().globalRecords();
    String meta = storage.db().tables().clusterMeta();
    LocalDateTime datestamp = LocalDateTime.of(2000, 1, 1, 0, 0);
    Promise<Void> removed = Promise.promise();
    Promise<Void> replace = Promise.promise();
    Future<Void> replacing = storage.db().withTransaction(conn -> conn.preparedQuery(
            "DELETE FROM " + records + " WHERE id = $1")
        .execute(Tuple.of(original))
        .onSuccess(_ -> removed.complete())
        .compose(_ -> replace.future())
        .compose(_ -> conn.preparedQuery("INSERT INTO " + records
            + " (id, local_id, source_id, payload) VALUES ($1, 'r', $2, '{}'::jsonb)")
            .execute(Tuple.of(replacement, source)))
        .compose(_ -> storage.clustering().assign(conn, replacement,
            ClusteringCharacterizationTest.keys(batched, "b")))
        .compose(_ -> conn.preparedQuery("UPDATE " + meta
            + " SET datestamp = $1 WHERE match_key_config_id = $2")
            .execute(Tuple.of(datestamp, batched)))
        .mapEmpty());
    await(removed.future());
    Future<Void> deleted;
    try {
      deleted = storage.ingest().delete("r", new SourceId(source), 1);
      // Observe the actual row-lock wait before committing a different UUID at the same key.
      Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
          await(storage.db().pool().preparedQuery("SELECT count(*) FROM pg_stat_activity"
                  + " WHERE wait_event_type = 'Lock' AND query = $1")
              .execute(Tuple.of("SELECT id FROM " + records
                  + " WHERE local_id = $1 AND source_id = $2 AND source_version = $3 FOR UPDATE")))
              .iterator().next().getLong(0) > 0);
    } finally {
      replace.complete();
      await(replacing);
    }
    await(deleted);
    assertEquals("An unlocked replacement's cluster must not be touched", datestamp,
        await(storage.db().pool().preparedQuery("SELECT datestamp FROM " + meta
                + " WHERE match_key_config_id = $1")
            .execute(Tuple.of(batched))).iterator().next().getLocalDateTime(0));
    assertTrue("An unlocked replacement must not be deleted",
        await(storage.globalRecords().findById(storage.db().pool(), replacement.toString()))
            .isPresent());
  }

  /**
   * A record that starts matching a CQL delete after the delete locked its records must not be
   * touched or deleted by it: the delete does not hold its row lock, and an update holding it
   * may be waiting for a cluster the delete has touched.
   */
  @Test
  public void deleteByCqlSkipsRecordThatMatchesAfterItsLock() throws Exception {
    UUID first = record("first", "A");
    UUID late = record("late", "B");
    assignBatch(List.of(rec(first, "a"), rec(late, "b")));
    UUID lateCluster = clusterOf(late);
    // late does not match the query yet
    String globalRecords = storage.db().tables().globalRecords();
    await(storage.db().pool().preparedQuery("UPDATE " + globalRecords
            + " SET source_id = $1 WHERE id = $2")
        .execute(Tuple.of(source + "-LATE", late)));
    ParsedCql cql = ParsedCql.parseWithSourceVersionNegation(
        ReservoirService.createDefinitionGlobalRecords(), "sourceId = " + source);
    // hold first's row lock so that the delete's lock statement waits
    Promise<Void> holdFirst = Promise.promise();
    Promise<Void> firstLocked = Promise.promise();
    Future<Void> blocker = storage.db().withTransaction(conn -> conn.preparedQuery(
            "SELECT id FROM " + globalRecords + " WHERE id = $1 FOR UPDATE")
        .execute(Tuple.of(first))
        .onSuccess(_ -> firstLocked.complete())
        .compose(_ -> holdFirst.future()));
    await(firstLocked.future());
    Promise<Void> holdUpdate = Promise.promise();
    Future<Void> deleted;
    Future<Void> update;
    try {
      deleted = storage.ingest().deleteByCql(cql);
      // the delete's lock statement has started and waits for first's row lock
      Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
          await(storage.db().pool().preparedQuery("SELECT count(*) FROM pg_stat_activity"
                  + " WHERE wait_event_type = 'Lock' AND query LIKE $1")
              .execute(Tuple.of("SELECT id FROM " + globalRecords + "%ORDER BY id FOR UPDATE")))
              .iterator().next().getLong(0) > 0);
      // late starts matching while the delete's lock statement waits ...
      await(storage.db().pool().preparedQuery("UPDATE " + globalRecords
              + " SET source_id = $1 WHERE id = $2")
          .execute(Tuple.of(source, late)));
      // ... and an update of it holds its row lock, then touches its cluster
      Promise<Void> lateLocked = Promise.promise();
      update = storage.db().withTransaction(conn -> conn.preparedQuery("UPDATE "
              + globalRecords + " SET payload = $1 WHERE id = $2")
          .execute(Tuple.of(new JsonObject().put("key", "C"), late))
          .onSuccess(_ -> lateLocked.complete())
          .compose(_ -> holdUpdate.future())
          .compose(_ -> conn.preparedQuery("UPDATE " + storage.db().tables().clusterMeta()
              + " SET datestamp = $1 WHERE cluster_id = $2")
              .execute(Tuple.of(LocalDateTime.now(), lateCluster)))
          .mapEmpty());
      await(lateLocked.future());
    } finally {
      holdFirst.complete();
    }
    await(blocker);
    try {
      Thread.sleep(300);
    } finally {
      holdUpdate.complete();
    }
    await(update);
    await(deleted);
    long left = await(storage.db().pool().preparedQuery("SELECT count(*) FROM "
            + globalRecords + " WHERE id = ANY($1)")
        .execute(Tuple.tuple().addArrayOfUUID(new UUID[] {first, late})))
        .iterator().next().getLong(0);
    assertEquals(1L, left);
    assertEquals(lateCluster, clusterOf(late));
  }

  @Test
  public void deleteByCqlDuringUpdateDoesNotDeadlock() throws Exception {
    ParsedCql cql = ParsedCql.parseWithSourceVersionNegation(
        ReservoirService.createDefinitionGlobalRecords(), "localId = r and sourceId = " + source);
    assertDeleteDuringUpdateDoesNotDeadlock(() -> storage.ingest().deleteByCql(cql));
  }
}
