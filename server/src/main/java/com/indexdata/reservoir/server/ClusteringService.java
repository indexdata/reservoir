package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.db.ClusterRepository;
import com.indexdata.reservoir.server.db.GlobalRecordRepository;
import com.indexdata.reservoir.server.db.RowStreamer;
import com.indexdata.reservoir.server.db.SqlBuilder;
import com.indexdata.reservoir.server.db.TenantDb;
import com.indexdata.reservoir.server.entity.GlobalRecord;
import com.indexdata.reservoir.server.entity.GlobalRecordJson;
import com.indexdata.reservoir.server.metrics.IngestMetrics;
import com.indexdata.reservoir.server.metrics.IngestMetricsNop;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Assigns global records to clusters, one record and one pool at a time, inside a transaction
 * owned by the caller. Optionally records pool initialization diagnostics.
 */
public class ClusteringService {
  private final TenantDb db;
  private final ClusterRepository clusters;
  private final GlobalRecordRepository globalRecords;
  private final InitializationDiagnostics diagnostics;

  ClusteringService(TenantDb db, ClusterRepository clusters, GlobalRecordRepository globalRecords,
      InitializationDiagnostics diagnostics) {
    this.db = db;
    this.clusters = clusters;
    this.globalRecords = globalRecords;
    this.diagnostics = diagnostics;
  }

  /** Diagnostics for pool initialization; null when disabled. */
  InitializationDiagnostics diagnostics() {
    return diagnostics;
  }

  /**
   * Assign a record to clusters in every pool of {@code matcherResults}. Pools are processed
   * sequentially in sorted pool id order, so statements (and any per-pool locks) are always
   * taken in the same order.
   */
  Future<Void> assign(SqlConnection conn, UUID globalId, List<MatcherResult> matcherResults) {
    return assignEach(conn, globalId, matcherResults, true);
  }

  /**
   * Assign a record to a cluster in one pool given its match keys. Takes the pool lock in shared
   * mode; the lock statement is pipelined with the first clustering statement. Waits for both,
   * so a failed lock does not return while the pipelined work is still running.
   */
  Future<Void> assign(SqlConnection conn, UUID globalId, MatcherResult matcherResult) {
    Future<Void> lock = clusters.lockPool(conn, matcherResult.poolId, false, this::clusterQuery);
    Future<Void> work = assignLocked(conn, globalId, matcherResult);
    return Future.join(lock, work).mapEmpty();
  }

  /**
   * Same as assign(conn, globalId, matcherResults) for a caller that already holds the shared
   * locks of all pools in matcherResults in this transaction, e.g. taken by the record upsert
   * with ClusterRepository.poolLockKeys.
   */
  Future<Void> assignWithPoolsLocked(SqlConnection conn, UUID globalId,
      List<MatcherResult> matcherResults) {
    return assignEach(conn, globalId, matcherResults, false);
  }

  private Future<Void> assignEach(SqlConnection conn, UUID globalId,
      List<MatcherResult> matcherResults, boolean lock) {
    List<MatcherResult> sorted = new ArrayList<>(matcherResults);
    sorted.sort(Comparator.comparing((MatcherResult r) -> r.poolId,
        Comparator.nullsFirst(Comparator.naturalOrder())));
    Future<Void> future = Future.succeededFuture();
    for (MatcherResult matcherResult : sorted) {
      future = future.compose(_ -> lock
          ? assign(conn, globalId, matcherResult)
          : assignLocked(conn, globalId, matcherResult));
    }
    return future;
  }

  private Future<Void> assignLocked(SqlConnection conn, UUID globalId,
      MatcherResult matcherResult) {
    if (matcherResult.keys.isEmpty()) {
      return clusters.removeClusterRecord(
          conn, globalId, matcherResult.poolId, this::clusterQuery);
    }
    UUID newClusterId = UUID.randomUUID();
    return updateClusterValues(conn, newClusterId, matcherResult)
        .compose(clustersFound -> {
          Iterator<UUID> iterator = clustersFound.iterator();
          if (!iterator.hasNext()) {
            return clusters.createMetaEntry(
                conn, newClusterId, matcherResult.poolId, this::clusterQuery);
          }
          return clusters.updateMetaEntries(conn, clustersFound, this::clusterQuery)
              .compose(_ -> {
                UUID targetClusterId = iterator.next();
                if (!iterator.hasNext()) {
                  return Future.succeededFuture(targetClusterId);
                }
                List<UUID> mergedIds = new ArrayList<>();
                iterator.forEachRemaining(mergedIds::add);
                return clusters.mergeClusters(
                        conn, targetClusterId, mergedIds, this::clusterQuery)
                    .map(targetClusterId);
              });
        })
        .compose(clusterId -> clusters.upsertClusterRecord(
            conn, globalId, matcherResult.poolId, clusterId, this::clusterQuery));
  }

  private Future<Set<UUID>> updateClusterValues(SqlConnection conn, UUID newClusterId,
      MatcherResult matcherResult) {
    Set<UUID> clustersFound = new HashSet<>();
    for (String key : matcherResult.keys) {
      if (key.isEmpty()) {
        return Future.succeededFuture(clustersFound);
      }
    }
    SqlBuilder.SqlQuery lookup = clusters.buildClusterValueLookupQuery(
        matcherResult.poolId, matcherResult.keys);
    Set<String> foundKeys = new HashSet<>();
    String stage = "lookup.keys=" + matcherResult.keys.size();
    Future<Void> explanation = diagnostics == null ? Future.succeededFuture()
        : diagnostics.explain(conn, lookup.sql(), lookup.params(), matcherResult.keys.size());
    return explanation
        .compose(_ -> clusterQuery(conn, stage, lookup.sql(), lookup.params()))
        .map(rowSet -> {
          rowSet.forEach(row -> {
            foundKeys.add(row.getString("match_value"));
            clustersFound.add(row.getUUID("cluster_id"));
          });
          if (diagnostics != null) {
            diagnostics.clusters(clustersFound.size());
          }
          return clustersFound.isEmpty() ? newClusterId : clustersFound.iterator().next();
        })
        .compose(clusterId -> {
          List<String> newValues = new ArrayList<>();
          for (String key : matcherResult.keys) {
            if (!foundKeys.contains(key)) {
              newValues.add(key);
            }
          }
          return clusters.addValuesToCluster(
              conn, clusterId, matcherResult.poolId, newValues, this::clusterQuery);
        })
        .map(clustersFound);
  }

  /** Match keys of one record, for batch assignment. */
  record RecordKeys(UUID recordId, Collection<String> keys) {
  }

  /**
   * Take the pool lock in exclusive mode for a batch. Take it before reading the batch's records,
   * so live ingest and deletes of the pool are either committed before the read or wait until
   * the batch commits; the lock is held until the transaction ends.
   */
  Future<Void> lockPoolForBatch(SqlConnection conn, String poolId) {
    return clusters.lockPool(conn, poolId, true, this::clusterQuery);
  }

  /**
   * Assign many records of one pool with a fixed number of statements. The caller must hold the
   * pool lock from lockPoolForBatch, taken before the records were read. The result equals
   * assigning the records one by one in list order (same grouping of records into clusters and
   * same match values per cluster; cluster ids are arbitrary in both).
   * One difference: a cluster that is created and merged away within the same batch never gets
   * a {@code cluster_meta} row, where one-by-one assignment leaves a deleted (empty) cluster.
   *
   * @param records records with distinct ids
   */
  Future<Void> assignBatch(SqlConnection conn, String poolId, List<RecordKeys> records) {
    List<UUID> removed = new ArrayList<>();
    List<UUID> recordIds = new ArrayList<>();
    List<UUID> recordClusters = new ArrayList<>();
    List<UUID> newClusters = new ArrayList<>();
    List<RecordKeys> matched = new ArrayList<>();
    Set<String> distinctKeys = new LinkedHashSet<>();
    for (RecordKeys rec : records) {
      if (rec.keys().isEmpty()) {
        removed.add(rec.recordId());
      } else if (rec.keys().contains("")) {
        // same as one-by-one: an empty key makes a singleton cluster without match values
        UUID clusterId = UUID.randomUUID();
        newClusters.add(clusterId);
        recordIds.add(rec.recordId());
        recordClusters.add(clusterId);
      } else {
        matched.add(rec);
        distinctKeys.addAll(rec.keys());
      }
    }
    return clusters.removeClusterRecords(conn, poolId, removed, this::clusterQuery)
        .compose(_ -> lookup(conn, poolId, distinctKeys))
        .compose(existing -> {
          BatchPlan plan = new BatchPlan(existing);
          for (RecordKeys rec : matched) {
            recordIds.add(rec.recordId());
            recordClusters.add(plan.add(rec.keys()));
          }
          plan.resolve(recordClusters);
          newClusters.addAll(plan.newRoots());
          List<UUID> mergeSources = new ArrayList<>();
          List<UUID> mergeTargets = new ArrayList<>();
          plan.merges(mergeSources, mergeTargets);
          List<UUID> valueClusters = new ArrayList<>();
          List<String> values = new ArrayList<>();
          plan.newValues(valueClusters, values);
          if (diagnostics != null) {
            diagnostics.clusters(plan.existingClusters().size());
          }
          return clusters.createMetaEntries(conn, poolId, newClusters, this::clusterQuery)
              .compose(_ -> clusters.updateMetaEntries(
                  conn, plan.existingClusters(), this::clusterQuery))
              .compose(_ -> clusters.mergeClusterPairs(
                  conn, mergeSources, mergeTargets, this::clusterQuery))
              .compose(_ -> clusters.addValues(
                  conn, poolId, valueClusters, values, this::clusterQuery))
              .compose(_ -> clusters.upsertClusterRecords(
                  conn, poolId, recordIds, recordClusters, this::clusterQuery));
        });
  }

  private Future<Map<String, UUID>> lookup(SqlConnection conn, String poolId,
      Collection<String> keys) {
    Map<String, UUID> existing = new HashMap<>();
    if (keys.isEmpty()) {
      return Future.succeededFuture(existing);
    }
    SqlBuilder.SqlQuery lookup = clusters.buildBatchValueLookupQuery(poolId, keys);
    Future<Void> explanation = diagnostics == null ? Future.succeededFuture()
        : diagnostics.explain(conn, lookup.sql(), lookup.params(), keys.size());
    return explanation
        .compose(_ -> clusterQuery(conn, "lookup.batch", lookup.sql(), lookup.params()))
        .map(rows -> {
          rows.forEach(row -> existing.put(row.getString("match_value"),
              row.getUUID("cluster_id")));
          return existing;
        });
  }

  /**
   * Cluster assignment of one batch, computed in memory with union-find over cluster ids.
   * Existing clusters are preferred as merge targets, so new clusters never absorb old ones.
   */
  static final class BatchPlan {
    private final Map<UUID, UUID> parent = new HashMap<>();
    private final Set<UUID> existing;
    private final Map<String, UUID> keyCluster;
    private final Map<String, UUID> newValues = new LinkedHashMap<>();
    private final List<UUID> created = new ArrayList<>();

    BatchPlan(Map<String, UUID> existingKeys) {
      this.keyCluster = new HashMap<>(existingKeys);
      this.existing = new LinkedHashSet<>(existingKeys.values());
    }

    /** Add one record's keys (in processing order); returns its cluster before resolve. */
    UUID add(Collection<String> keys) {
      UUID target = null;
      for (String key : keys) {
        UUID found = keyCluster.get(key);
        if (found != null) {
          target = target == null ? find(found) : union(target, found);
        }
      }
      if (target == null) {
        target = UUID.randomUUID();
        created.add(target);
      }
      for (String key : keys) {
        if (!keyCluster.containsKey(key)) {
          keyCluster.put(key, target);
          newValues.put(key, target);
        }
      }
      return target;
    }

    UUID find(UUID id) {
      UUID root = id;
      UUID next;
      while ((next = parent.get(root)) != null) {
        root = next;
      }
      UUID cur = id;
      while (!cur.equals(root)) {
        UUID up = parent.get(cur);
        parent.put(cur, root);
        cur = up;
      }
      return root;
    }

    UUID union(UUID a, UUID b) {
      UUID ra = find(a);
      UUID rb = find(b);
      if (ra.equals(rb)) {
        return ra;
      }
      if (existing.contains(rb) && !existing.contains(ra)) {
        UUID t = ra;
        ra = rb;
        rb = t;
      }
      parent.put(rb, ra);
      return ra;
    }

    /** Replace each cluster in the list by its final (root) cluster. */
    void resolve(List<UUID> clusterIds) {
      clusterIds.replaceAll(this::find);
    }

    /** Existing clusters found by any key of the batch; all get their datestamp bumped. */
    Set<UUID> existingClusters() {
      return existing;
    }

    /** New clusters that survive the batch (need a cluster_meta row). */
    List<UUID> newRoots() {
      List<UUID> roots = new ArrayList<>();
      for (UUID id : created) {
        if (find(id).equals(id)) {
          roots.add(id);
        }
      }
      return roots;
    }

    /** Existing clusters merged into another existing cluster. */
    void merges(List<UUID> sources, List<UUID> targets) {
      for (UUID id : existing) {
        UUID root = find(id);
        if (!root.equals(id)) {
          sources.add(id);
          targets.add(root);
        }
      }
    }

    /** Keys not yet in the database, with their final cluster. */
    void newValues(List<UUID> clusterIds, List<String> values) {
      newValues.forEach((key, cluster) -> {
        clusterIds.add(find(cluster));
        values.add(key);
      });
    }
  }

  /** Run the pool matcher for one record and assign it, with diagnostics. */
  Future<Void> initializeRecord(SqlConnection connection, IngestMatcher matcher,
      IngestMetrics metrics, UUID globalId, JsonObject record) {
    return stage("matcher", () -> MatcherRegistry.runMatcher(matcher, metrics, record))
        .compose(result -> {
          if (diagnostics != null) {
            diagnostics.keys(result.keys.size());
          }
          return assign(connection, globalId, result);
        }).andThen(result -> {
          if (diagnostics != null) {
            diagnostics.recordDone(result.succeeded());
          }
        });
  }

  /**
   * Re-assign every global record in one pool by streaming all records over one connection.
   * @return number of records processed
   */
  Future<Integer> initializeAll(SqlConnection connection, IngestMatcher matcher) {
    IngestMetrics metrics = new IngestMetricsNop();
    return initializeAll(connection, rec -> initializeRecord(connection, matcher, metrics,
        rec.id(), GlobalRecordJson.toJson(rec)));
  }

  Future<Integer> initializeAll(SqlConnection connection,
      Function<GlobalRecord, Future<Void>> perRecord) {
    AtomicInteger totalRecords = new AtomicInteger();
    long[] fetchStart = {diagnostics == null ? 0 : System.nanoTime()};
    return RowStreamer.streamAsync(connection, globalRecords.selectAllQuery(),
        Storage.sqlStreamFetchSize,
        row -> {
          if (diagnostics != null) {
            diagnostics.elapsed("fetch.wait", fetchStart[0], true);
          }
          totalRecords.incrementAndGet();
          return perRecord.apply(GlobalRecordRepository.fromRow(row))
              .onSuccess(_ -> {
                if (diagnostics != null) {
                  fetchStart[0] = System.nanoTime();
                }
              });
        },
        () -> {
          if (diagnostics != null) {
            diagnostics.elapsed("fetch.wait", fetchStart[0], true);
          }
          return Future.succeededFuture(totalRecords.get());
        });
  }

  /** Measure a stage when diagnostics are enabled. */
  <T> Future<T> stage(String stage, Supplier<Future<T>> action) {
    return diagnostics == null ? action.get() : diagnostics.measure(stage, action);
  }

  /** Run in a transaction, measuring acquire/begin and commit when diagnostics are enabled. */
  <T> Future<T> transaction(Function<SqlConnection, Future<T>> action) {
    if (diagnostics == null) {
      return db.withTransaction(action);
    }
    long start = System.nanoTime();
    long[] finish = {0};
    return db.withTransaction(connection -> {
      diagnostics.elapsed("acquire.begin", start, true);
      return action.apply(connection).andThen(_ -> finish[0] = System.nanoTime());
    }).andThen(result -> {
      if (finish[0] != 0) {
        diagnostics.elapsed("transaction.finish", finish[0], result.succeeded());
      }
    });
  }

  private Future<RowSet<Row>> clusterQuery(SqlConnection connection, String stage,
      String sql, Tuple parameters) {
    if (diagnostics == null) {
      return connection.preparedQuery(sql).execute(parameters);
    }
    return stage(stage, () -> connection.preparedQuery(sql).execute(parameters))
        .map(rows -> {
          diagnostics.rows(stage, rows.rowCount());
          return rows;
        });
  }
}
