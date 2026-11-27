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
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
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
    List<MatcherResult> sorted = new ArrayList<>(matcherResults);
    sorted.sort(Comparator.comparing((MatcherResult r) -> r.poolId,
        Comparator.nullsFirst(Comparator.naturalOrder())));
    Future<Void> future = Future.succeededFuture();
    for (MatcherResult matcherResult : sorted) {
      future = future.compose(_ -> assign(conn, globalId, matcherResult));
    }
    return future;
  }

  /** Assign a record to a cluster in one pool given its match keys. */
  Future<Void> assign(SqlConnection conn, UUID globalId, MatcherResult matcherResult) {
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
