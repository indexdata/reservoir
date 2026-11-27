package com.indexdata.reservoir.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Pins the current per-record cluster assignment behaviour, including known quirks (no cluster
 * splits, merged-away clusters kept as OAI tombstones, the cluster a record leaves is not
 * touched, empty-string keys make singleton clusters).
 */
@RunWith(VertxUnitRunner.class)
public class ClusteringCharacterizationTest extends TestBase {
  private Storage storage;
  private String source;
  private String pool;
  private String pool2;

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  @Before
  public void setUp() throws Exception {
    storage = new Storage(vertx, TENANT_1, HttpMethod.POST);
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    source = "CHAR-" + suffix;
    pool = "char-pool-" + suffix;
    pool2 = "char-pool2-" + suffix;
    for (String p : List.of(pool, pool2)) {
      await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().poolConfig()
          + " (id) VALUES ($1)").execute(Tuple.of(p)));
    }
  }

  @After
  public void tearDown() throws Exception {
    var tables = storage.db().tables();
    for (String p : List.of(pool, pool2)) {
      // cascades to cluster_meta, cluster_records and cluster_values
      await(storage.db().pool().preparedQuery("DELETE FROM " + tables.poolConfig()
          + " WHERE id = $1").execute(Tuple.of(p)));
    }
    await(storage.db().pool().preparedQuery("DELETE FROM " + tables.globalRecords()
        + " WHERE source_id = $1").execute(Tuple.of(source)));
  }

  private UUID record(String localId) throws Exception {
    UUID id = UUID.randomUUID();
    await(storage.db().pool().preparedQuery("INSERT INTO " + storage.db().tables().globalRecords()
            + " (id, local_id, source_id, payload) VALUES ($1, $2, $3, '{}'::jsonb)")
        .execute(Tuple.of(id, localId, source)));
    return id;
  }

  static MatcherResult keys(String poolId, String... keys) {
    MatcherResult result = new MatcherResult();
    result.poolId = poolId;
    result.keys = new LinkedHashSet<>(List.of(keys));
    return result;
  }

  private void assign(UUID recordId, String... keys) throws Exception {
    assign(recordId, List.of(keys(pool, keys)));
  }

  private void assign(UUID recordId, List<MatcherResult> results) throws Exception {
    await(storage.db().withTransaction(conn ->
        storage.updateMatchKeyValues(conn, recordId, results, null)));
    // datestamps have microsecond resolution; keep steps apart
    Thread.sleep(5);
  }

  private Map<UUID, Set<UUID>> clusters(String poolId) throws Exception {
    Map<UUID, Set<UUID>> result = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, record_id FROM "
        + storage.db().tables().clusterRecords() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(poolId)))) {
      result.computeIfAbsent(row.getUUID("cluster_id"), _ -> new LinkedHashSet<>())
          .add(row.getUUID("record_id"));
    }
    return result;
  }

  private Map<UUID, Set<String>> values(String poolId) throws Exception {
    Map<UUID, Set<String>> result = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, match_value FROM "
        + storage.db().tables().clusterValues() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(poolId)))) {
      result.computeIfAbsent(row.getUUID("cluster_id"), _ -> new LinkedHashSet<>())
          .add(row.getString("match_value"));
    }
    return result;
  }

  private Map<UUID, LocalDateTime> metas(String poolId) throws Exception {
    Map<UUID, LocalDateTime> result = new HashMap<>();
    for (Row row : await(storage.db().pool().preparedQuery("SELECT cluster_id, datestamp FROM "
        + storage.db().tables().clusterMeta() + " WHERE match_key_config_id = $1")
        .execute(Tuple.of(poolId)))) {
      result.put(row.getUUID("cluster_id"), row.getLocalDateTime("datestamp"));
    }
    return result;
  }

  private UUID clusterOf(UUID recordId) throws Exception {
    return clusterOf(pool, recordId);
  }

  private UUID clusterOf(String poolId, UUID recordId) throws Exception {
    for (var e : clusters(poolId).entrySet()) {
      if (e.getValue().contains(recordId)) {
        return e.getKey();
      }
    }
    return null;
  }

  @Test
  public void sharedKeyJoinsCluster() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    UUID r3 = record("r3");
    assign(r1, "a");
    assign(r2, "a", "b");
    assign(r3, "c");
    assertEquals(clusterOf(r1), clusterOf(r2));
    assertNotEquals(clusterOf(r1), clusterOf(r3));
    assertEquals(Set.of("a", "b"), values(pool).get(clusterOf(r1)));
    assertEquals(Set.of("c"), values(pool).get(clusterOf(r3)));
    assertEquals(2, metas(pool).size());
  }

  @Test
  public void reassigningWithSameKeysIsStable() throws Exception {
    UUID r1 = record("r1");
    assign(r1, "a");
    UUID cluster = clusterOf(r1);
    LocalDateTime before = metas(pool).get(cluster);
    assign(r1, "a");
    assertEquals(cluster, clusterOf(r1));
    assertEquals(1, metas(pool).size());
    assertTrue(metas(pool).get(cluster).isAfter(before));
  }

  @Test
  public void movedRecordLeavesValuesAndDoesNotTouchOldCluster() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    assign(r1, "a");
    assign(r2, "b");
    UUID oldCluster = clusterOf(r1);
    UUID newCluster = clusterOf(r2);
    Map<UUID, LocalDateTime> before = metas(pool);
    assign(r1, "b");
    assertEquals(newCluster, clusterOf(r1));
    assertEquals(Set.of(r1, r2), clusters(pool).get(newCluster));
    // no split: the old cluster keeps its value, has no records, and its datestamp is unchanged
    assertNull(clusters(pool).get(oldCluster));
    assertEquals(Set.of("a"), values(pool).get(oldCluster));
    assertEquals(before.get(oldCluster), metas(pool).get(oldCluster));
    assertTrue(metas(pool).get(newCluster).isAfter(before.get(newCluster)));
    // the stale value still routes new records to the empty cluster
    UUID r3 = record("r3");
    assign(r3, "a");
    assertEquals(oldCluster, clusterOf(r3));
  }

  @Test
  public void linkingRecordMergesTwoClusters() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    UUID r3 = record("r3");
    assign(r1, "a");
    assign(r2, "b");
    Map<UUID, LocalDateTime> before = metas(pool);
    assign(r3, "a", "b", "c");
    UUID target = clusterOf(r3);
    assertEquals(Set.of(r1, r2, r3), clusters(pool).get(target));
    assertEquals(1, clusters(pool).size());
    assertEquals(Map.of(target, Set.of("a", "b", "c")), values(pool));
    // merged-away cluster_meta is kept (OAI deletion marker) and its datestamp bumped
    Map<UUID, LocalDateTime> after = metas(pool);
    assertEquals(before.keySet(), after.keySet());
    for (UUID id : after.keySet()) {
      assertTrue(after.get(id).isAfter(before.get(id)));
    }
  }

  @Test
  public void chainOfThreeClustersMergesInOneStep() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    UUID r3 = record("r3");
    UUID r4 = record("r4");
    assign(r1, "a");
    assign(r2, "b");
    assign(r3, "c");
    assign(r4, "a", "b", "c");
    assertEquals(1, clusters(pool).size());
    assertEquals(Set.of(r1, r2, r3, r4), clusters(pool).get(clusterOf(r4)));
    assertEquals(Set.of("a", "b", "c"), values(pool).get(clusterOf(r4)));
    assertEquals(3, metas(pool).size());
  }

  @Test
  public void noKeysRemovesRecordAndTouchesCluster() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    assign(r1, "a");
    assign(r2, "a");
    UUID cluster = clusterOf(r1);
    LocalDateTime before = metas(pool).get(cluster);
    assign(r1);
    assertNull(clusterOf(r1));
    assertEquals(Set.of(r2), clusters(pool).get(cluster));
    assertTrue(metas(pool).get(cluster).isAfter(before));
    assertEquals(Set.of("a"), values(pool).get(cluster));
  }

  @Test
  public void emptyStringKeyMakesSingletonCluster() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    assign(r1, "x", "");
    UUID first = clusterOf(r1);
    assertFalse(values(pool).containsKey(first));
    assertTrue(values(pool).isEmpty());
    assign(r2, "x");
    assertNotEquals(first, clusterOf(r2));
    // re-ingesting makes yet another cluster; the old one stays without records
    assign(r1, "x", "");
    UUID second = clusterOf(r1);
    assertNotEquals(first, second);
    assertNotEquals(clusterOf(r2), second);
    assertNull(clusters(pool).get(first));
    assertTrue(metas(pool).containsKey(first));
  }

  @Test
  public void multiplePoolsAreIndependent() throws Exception {
    UUID r1 = record("r1");
    UUID r2 = record("r2");
    assign(r1, List.of(keys(pool, "a"), keys(pool2, "z")));
    assign(r2, List.of(keys(pool, "b"), keys(pool2, "z")));
    assertNotEquals(clusterOf(pool, r1), clusterOf(pool, r2));
    assertEquals(clusterOf(pool2, r1), clusterOf(pool2, r2));
    assertEquals(Set.of("z"), values(pool2).get(clusterOf(pool2, r1)));
  }
}
