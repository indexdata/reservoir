package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.db.ClusterRepository;
import com.indexdata.reservoir.server.db.GlobalRecordRepository;
import com.indexdata.reservoir.server.db.TenantDb;
import com.indexdata.reservoir.server.entity.GlobalRecordJson;
import com.indexdata.reservoir.server.entity.IngestOutcome;
import com.indexdata.reservoir.server.metrics.IngestMetrics;
import com.indexdata.reservoir.util.ReadStreamConsumer;
import com.indexdata.reservoir.util.SourceId;
import com.indexdata.reservoir.util.readstream.LargeJsonReadStream;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.SqlConnection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Ingests global records: runs matchers outside any transaction, then writes the record and its
 * cluster assignments in one transaction per record.
 */
public class IngestService {
  private static final Logger log = LogManager.getLogger(IngestService.class);

  /** A validated record to insert or update. */
  record RecordUpsert(String localId, SourceId sourceId, int sourceVersion, JsonObject payload) {
  }

  /** Writes one record and its cluster assignments inside the caller's transaction. */
  @FunctionalInterface
  interface RecordWriter {
    /** Returns true when the record was inserted, false when an existing one was updated. */
    Future<Boolean> write(SqlConnection conn, RecordUpsert upsert, List<MatcherResult> keys);
  }

  private final TenantDb db;
  private final GlobalRecordRepository globalRecords;
  private final ClusterRepository clusters;
  private final MatcherRegistry matchers;
  private final RecordWriter writer;

  IngestService(TenantDb db, GlobalRecordRepository globalRecords, ClusterRepository clusters,
      ClusteringService clustering, MatcherRegistry matchers) {
    this(db, globalRecords, clusters, matchers, (conn, upsert, keys) -> {
      UUID candidateId = UUID.randomUUID();
      // the upsert takes the shared pool locks, so clustering does not need its own statement
      List<String> lockKeys = clusters.poolLockKeys(keys.stream().map(r -> r.poolId).toList());
      return globalRecords.upsert(conn, candidateId, upsert.localId(), upsert.sourceId(),
              upsert.sourceVersion(), upsert.payload(), lockKeys)
          .compose(id -> clustering.assignWithPoolsLocked(conn, id, keys)
              .map(_ -> id.equals(candidateId)));
    });
  }

  private IngestService(TenantDb db, GlobalRecordRepository globalRecords,
      ClusterRepository clusters, MatcherRegistry matchers, RecordWriter writer) {
    this.db = db;
    this.globalRecords = globalRecords;
    this.clusters = clusters;
    this.matchers = matchers;
    this.writer = writer;
  }

  /** Same service with another record writer; for tests that inject write failures. */
  IngestService withWriter(RecordWriter recordWriter) {
    return new IngestService(db, globalRecords, clusters, matchers, recordWriter);
  }

  /** Insert, update or delete (when the record has delete=true) one global record. */
  Future<IngestOutcome> ingest(SourceId sourceId, int sourceVersion, JsonObject globalRecord,
      List<IngestMatcher> ingestMatchers, IngestMetrics ingestMetrics) {
    return ingest(sourceId, sourceVersion, globalRecord, ingestMatchers, ingestMetrics,
        IngestGuard.NONE);
  }

  /** Ingest with a guard executed inside the transaction that writes the record. */
  Future<IngestOutcome> ingest(SourceId sourceId, int sourceVersion, JsonObject globalRecord,
      List<IngestMatcher> ingestMatchers, IngestMetrics ingestMetrics, IngestGuard guard) {
    long startTime = System.nanoTime();
    return ingest2(sourceId, sourceVersion, globalRecord, ingestMatchers, ingestMetrics, guard)
        .onComplete(_ -> ingestMetrics.recordStoring(
            System.nanoTime() - startTime, TimeUnit.NANOSECONDS));
  }

  private Future<IngestOutcome> ingest2(SourceId sourceId, int sourceVersion,
      JsonObject globalRecord, List<IngestMatcher> ingestMatchers, IngestMetrics ingestMetrics,
      IngestGuard guard) {
    final String localIdentifier = globalRecord.getString(GlobalRecordJson.LOCAL_ID);
    if (localIdentifier == null) {
      ingestMetrics.incrementRecordsIgnored();
      return Future.failedFuture("localId required");
    }
    if (Boolean.TRUE.equals(globalRecord.getBoolean("delete"))) {
      return delete(localIdentifier, sourceId, sourceVersion, guard)
          .map(_ -> {
            ingestMetrics.incrementRecordsDeleted();
            return IngestOutcome.DELETED;
          });
    }
    final JsonObject payload = globalRecord.getJsonObject(GlobalRecordJson.PAYLOAD);
    if (payload == null) {
      ingestMetrics.incrementRecordsIgnored();
      return Future.failedFuture("payload required");
    }
    if (sourceId == null) {
      ingestMetrics.incrementRecordsIgnored();
      return Future.failedFuture("sourceId required");
    }
    RecordUpsert upsert = new RecordUpsert(localIdentifier, sourceId, sourceVersion, payload);
    return MatcherRegistry.runMatchers(ingestMatchers, ingestMetrics, globalRecord)
        .compose(results -> write(results.size(), upsert, results, guard))
        .map(inserted -> {
          if (inserted) {
            ingestMetrics.incrementRecordsInserted();
            return IngestOutcome.INSERTED;
          }
          ingestMetrics.incrementRecordsUpdated();
          return IngestOutcome.UPDATED;
        });
  }

  private Future<Boolean> write(int retryCount, RecordUpsert upsert, List<MatcherResult> keys,
      IngestGuard guard) {
    return db.withTransaction(conn -> guard.check(conn)
            .compose(_ -> writer.write(conn, upsert, keys)))
        // Retry unique violations in a new transaction, rechecking the guard on each attempt.
        .recover(e -> {
          if (retryCount == 0 || !(e instanceof PgException pgException)
              || !"23505".equals(pgException.getSqlState())) {
            return Future.failedFuture(e);
          }
          return write(retryCount - 1, upsert, keys, guard);
        });
  }

  /**
   * Delete one global record and touch the clusters it belonged to. Lock order, as in ingest:
   * the shared locks of all pools (so the delete waits for running pool initialization
   * batches), then the global record row, then cluster_meta rows. Touch and delete only the
   * locked UUID, since the natural key may match an unlocked replacement in a later statement.
   */
  Future<Void> delete(String localIdentifier, SourceId sourceId, int sourceVersion) {
    return delete(localIdentifier, sourceId, sourceVersion, IngestGuard.NONE);
  }

  private Future<Void> delete(String localIdentifier, SourceId sourceId, int sourceVersion,
      IngestGuard guard) {
    return db.withTransaction(conn -> guard.check(conn)
        .compose(_ -> clusters.lockAllPoolsShared(conn))
        .compose(_ -> globalRecords.lockForDeleteByKey(
            conn, localIdentifier, sourceId, sourceVersion))
        .compose(ids -> ids.isEmpty() ? Future.succeededFuture()
            : clusters.touchForDeletedRecords(conn, ids, null)
                .compose(_ -> globalRecords.deleteByIds(conn, ids))));
  }

  /**
   * Delete global records matching a parsed CQL query and update cluster datestamps, in one
   * transaction with the same lock order as single deletes. The datestamp update and the delete
   * use the ids locked first, so they never reach a record this transaction has not locked.
   */
  public Future<Void> deleteByCql(ParsedCql cql) {
    return db.withTransaction(conn -> clusters.lockAllPoolsShared(conn)
        .compose(_ -> globalRecords.lockForDeleteWhere(conn, cql.where()))
        .compose(ids -> ids.isEmpty() ? Future.succeededFuture()
            : clusters.touchForDeletedRecords(conn, ids, cql.negatedSourceVersionWhere())
                .compose(updated -> {
                  log.info("Number of meta records updated = {}", updated);
                  return globalRecords.deleteByIds(conn, ids);
                })));
  }

  /** Update/insert a set of global records from a JSON read stream. */
  public Future<Void> updateGlobalRecords(LargeJsonReadStream request) {
    return matchers.availableIngestMatchers()
        .compose(ingestMatchers -> new ReadStreamConsumer<JsonObject, Void>()
            .consume(request, r -> {
              JsonObject topRecord = request.topLevelObject();
              SourceId sourceId = new SourceId(
                  topRecord.getString(GlobalRecordJson.SOURCE_ID));
              IngestMetrics ingestMetrics = IngestMetrics.create().withSource(sourceId);
              Integer sourceVersion = topRecord.getInteger(
                  GlobalRecordJson.SOURCE_VERSION, 1);
              r.put(GlobalRecordJson.SOURCE_ID, sourceId.toString());
              r.put(GlobalRecordJson.SOURCE_VERSION, sourceVersion);
              return ingest(sourceId, sourceVersion, r, ingestMatchers, ingestMetrics)
                  .mapEmpty();
            }));
  }
}
