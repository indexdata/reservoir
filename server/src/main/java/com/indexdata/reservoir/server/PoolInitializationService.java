package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.ClusteringService.RecordKeys;
import com.indexdata.reservoir.server.db.GlobalRecordRepository;
import com.indexdata.reservoir.server.db.PoolInitJobRepository;
import com.indexdata.reservoir.server.db.PoolInitJobRepository.Claim;
import com.indexdata.reservoir.server.db.PoolInitJobRepository.CreatedJob;
import com.indexdata.reservoir.server.db.PoolInitJobRepository.LockedJob;
import com.indexdata.reservoir.server.entity.GlobalRecord;
import com.indexdata.reservoir.server.entity.GlobalRecordJson;
import com.indexdata.reservoir.server.entity.PoolInitJobJson;
import com.indexdata.reservoir.server.metrics.IngestMetrics;
import com.indexdata.reservoir.server.metrics.IngestMetricsNop;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.SqlConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.okapi.common.HttpResponse;

/** Asynchronous, resumable pool initialization jobs. */
class PoolInitializationService {
  private static final Logger log = LogManager.getLogger(PoolInitializationService.class);
  static final int DEFAULT_BATCH_SIZE = 500;

  /** Records per batch transaction; RESERVOIR_INIT_BATCH_SIZE overrides the default. */
  static int batchSize = batchSize(System.getenv("RESERVOIR_INIT_BATCH_SIZE"));

  static int batchSize(String value) {
    try {
      return value == null ? DEFAULT_BATCH_SIZE : Math.max(1, Integer.parseInt(value.trim()));
    } catch (NumberFormatException e) {
      log.warn("Invalid RESERVOIR_INIT_BATCH_SIZE {}", value);
      return DEFAULT_BATCH_SIZE;
    }
  }

  private enum BatchResult {
    MORE,
    STOP
  }

  private static Storage writeStorage(RoutingContext ctx) {
    return new Storage(ctx.vertx(), Tenant.get(ctx), HttpMethod.POST);
  }

  Future<Void> post(RoutingContext ctx) {
    Storage storage = writeStorage(ctx);
    PoolInitJobRepository jobs = storage.poolInitJobs();
    String poolId = Util.getPathParameter(ctx, "id");
    return storage.poolConfigs().findById(storage.db().client(), poolId)
        .compose(pool -> {
          if (pool.isEmpty()) {
            HttpResponse.responseError(ctx, 404, "Pool " + poolId + " not found");
            return Future.succeededFuture();
          }
          return jobs.create(storage.db().client(), poolId)
              .compose(created -> {
                if (created.isEmpty()) {
                  HttpResponse.responseError(ctx, 409,
                      "A pool initialization job is already running for this tenant");
                  return Future.succeededFuture();
                }
                CreatedJob job = created.get();
                startClaim(ctx.vertx(), storage, job.claim());
                String location = ctx.request().absoluteURI() + "/" + job.claim().jobId();
                return HttpResponse.responseJson(ctx, 201)
                    .putHeader("Location", location)
                    .end(PoolInitJobJson.toJson(job.job()).encode());
              });
        });
  }

  Future<Void> get(RoutingContext ctx) {
    Storage storage = writeStorage(ctx);
    PoolInitJobRepository jobs = storage.poolInitJobs();
    String poolId = Util.getPathParameter(ctx, "id");
    UUID jobId = UUID.fromString(Util.getPathParameter(ctx, "jobId"));
    return jobs.claimExpired(storage.db().client(), poolId, jobId)
        .compose(claim -> {
          claim.ifPresent(value -> startClaim(ctx.vertx(), storage, value));
          return jobs.findById(storage.db().client(), poolId, jobId);
        })
        .compose(job -> {
          if (job.isEmpty()) {
            HttpResponse.responseError(ctx, 404,
                "Pool initialization job " + jobId + " not found");
            return Future.succeededFuture();
          }
          return HttpResponse.responseJson(ctx, 200)
              .end(PoolInitJobJson.toJson(job.get()).encode());
        });
  }

  Future<Void> getAll(RoutingContext ctx) {
    Storage storage = writeStorage(ctx);
    PoolInitJobRepository jobs = storage.poolInitJobs();
    String poolId = Util.getPathParameter(ctx, "id");
    return storage.poolConfigs().findById(storage.db().client(), poolId)
        .compose(pool -> {
          if (pool.isEmpty()) {
            HttpResponse.responseError(ctx, 404, "Pool " + poolId + " not found");
            return Future.succeededFuture();
          }
          return jobs.claimNextExpired(storage.db().client(), poolId)
              .compose(claim -> {
                claim.ifPresent(value -> startClaim(ctx.vertx(), storage, value));
                return jobs.findByPoolId(storage.db().client(), poolId);
              })
              .compose(found -> HttpResponse.responseJson(ctx, 200)
                  .end(PoolInitJobJson.toJsonArray(found).encode()));
        });
  }

  Future<Void> delete(RoutingContext ctx) {
    Storage storage = writeStorage(ctx);
    String poolId = Util.getPathParameter(ctx, "id");
    UUID jobId = UUID.fromString(Util.getPathParameter(ctx, "jobId"));
    return storage.poolInitJobs().cancelOrDelete(poolId, jobId)
        .compose(found -> {
          if (!found) {
            HttpResponse.responseError(ctx, 404,
                "Pool initialization job " + jobId + " not found");
            return Future.succeededFuture();
          }
          return ctx.response().setStatusCode(204).end();
        });
  }

  /**
   * Synchronously initialize a pool (populate clusters for all global records).
   * @return number of records processed, or null if pool not found
   */
  static Future<Integer> initializePool(Storage storage, String id) {
    ClusteringService clustering = storage.clustering(InitializationDiagnostics.create(
        storage.getTenant(), id, UUID.randomUUID().toString()));
    InitializationDiagnostics diagnostics = clustering.diagnostics();
    return storage.db().withConnection(connection ->
        storage.poolConfigs().findById(connection, id)
            .compose(optConfig -> {
              if (optConfig.isEmpty()) {
                return Future.succeededFuture(null);
              }
              return storage.matchers().createIngestMatcher(optConfig.get())
                  .compose(matcher -> clustering.initializeAll(connection, matcher));
            })
    ).andThen(result -> {
      if (diagnostics != null) {
        String status;
        if (result.failed()) {
          status = "failed";
        } else {
          status = result.result() == null ? "not_found" : "completed";
        }
        diagnostics.summary(status);
      }
    });
  }

  private void startClaim(Vertx vertx, Storage storage, Claim claim) {
    ClusteringService clustering = storage.clustering(InitializationDiagnostics.create(
        storage.getTenant(), claim.poolId(), claim.jobId().toString()));
    storage.poolConfigs().findById(storage.db().client(), claim.poolId())
        .compose(pool -> pool.isEmpty()
            ? Future.failedFuture("Pool " + claim.poolId() + " not found")
            : storage.matchers().createIngestMatcher(pool.get()))
        .onSuccess(matcher -> runBatch(vertx, storage, clustering, claim, matcher,
            new IngestMetricsNop()))
        .onFailure(error -> failJob(storage, clustering, claim, error));
  }

  private void runBatch(Vertx vertx, Storage storage, ClusteringService clustering, Claim claim,
      IngestMatcher matcher, IngestMetrics ingestMetrics) {
    clustering.stage("batch",
            () -> processBatch(storage, clustering, claim, matcher, ingestMetrics))
        .onSuccess(result -> {
          if (result == BatchResult.MORE) {
            vertx.runOnContext(_ ->
                runBatch(vertx, storage, clustering, claim, matcher, ingestMetrics));
          } else if (clustering.diagnostics() != null) {
            clustering.diagnostics().summary("stopped");
          }
        })
        .onFailure(error -> failJob(storage, clustering, claim, error));
  }

  private Future<BatchResult> processBatch(Storage storage, ClusteringService clustering,
      Claim claim, IngestMatcher matcher, IngestMetrics ingestMetrics) {
    PoolInitJobRepository jobs = storage.poolInitJobs();
    return clustering.transaction(connection ->
        jobs.lockRunning(connection, claim.jobId())
            .compose(locked -> {
              if (locked.isEmpty()) {
                return Future.succeededFuture(BatchResult.STOP);
              }
              LockedJob job = locked.get();
              if (!claim.token().equals(job.claimToken())) {
                return Future.succeededFuture(BatchResult.STOP);
              }
              return initializeBatch(connection, storage.globalRecords(), clustering, matcher,
                  ingestMetrics, job.checkpoint())
                  .compose(records -> records.isEmpty()
                      ? jobs.markCompleted(connection, claim).map(BatchResult.STOP)
                      : jobs.advanceCheckpoint(connection, claim, records.getLast().id(),
                          records.size()).map(BatchResult.MORE));
            }));
  }

  /**
   * Initialize the next batch of records after the checkpoint in the caller's transaction. The
   * pool lock is taken before the records are read, so the batch neither works on payloads that
   * live ingest has changed since nor assigns records that a delete has removed since.
   *
   * @return the batch's records; empty when there are no more
   */
  static Future<List<GlobalRecord>> initializeBatch(SqlConnection connection,
      GlobalRecordRepository globalRecords, ClusteringService clustering, IngestMatcher matcher,
      IngestMetrics ingestMetrics, UUID checkpoint) {
    return clustering.lockPoolForBatch(connection, matcher.poolId)
        .compose(_ -> clustering.stage("fetch", () ->
            globalRecords.selectBatchAfter(connection, checkpoint, batchSize)))
        .compose(records -> records.isEmpty() ? Future.succeededFuture(records)
            : assignRecords(clustering, connection, matcher, ingestMetrics, records)
                .map(records));
  }

  private static Future<Void> assignRecords(ClusteringService clustering,
      SqlConnection connection, IngestMatcher matcher, IngestMetrics ingestMetrics,
      List<GlobalRecord> records) {
    // Run the matchers first (no cluster writes yet), then assign the whole batch at once.
    List<RecordKeys> keys = new ArrayList<>(records.size());
    Future<Void> future = Future.succeededFuture();
    for (GlobalRecord record : records) {
      future = future.compose(_ -> {
        JsonObject globalRecord = GlobalRecordJson.toJson(record);
        return clustering.stage("matcher",
                () -> MatcherRegistry.runMatcher(matcher, ingestMetrics, globalRecord))
            .map(result -> {
              if (clustering.diagnostics() != null) {
                clustering.diagnostics().keys(result.keys.size());
              }
              keys.add(new RecordKeys(record.id(), result.keys));
              return null;
            });
      });
    }
    return future
        .compose(_ -> clustering.stage("assign",
            () -> clustering.assignBatch(connection, matcher.poolId, keys)))
        .andThen(result -> {
          if (clustering.diagnostics() != null) {
            // on a matcher failure, count the records up to the failing one, not the whole batch
            int done = result.succeeded() ? records.size()
                : Math.min(keys.size() + 1, records.size());
            for (int i = 0; i < done; i++) {
              clustering.diagnostics().recordDone(result.succeeded());
            }
          }
        });
  }

  private void failJob(Storage storage, ClusteringService clustering, Claim claim,
      Throwable error) {
    if (clustering.diagnostics() != null) {
      clustering.diagnostics().summary("failed");
    }
    log.error("Pool initialization failed tenant={} pool={} job={}", storage.getTenant(),
        claim.poolId(), claim.jobId(), error);
    storage.poolInitJobs().markFailed(storage.db().client(), claim, error.getMessage())
        .onFailure(updateError -> log.error("Unable to record pool initialization failure job={}",
            claim.jobId(), updateError));
  }
}
