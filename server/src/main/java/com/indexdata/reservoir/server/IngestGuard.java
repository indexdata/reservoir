package com.indexdata.reservoir.server;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlConnection;

/**
 * Check run inside the transaction that writes an ingested record, before any write. A failed
 * future aborts the transaction (used by the OAI-PMH harvester to fence writes after a lost claim).
 */
@FunctionalInterface
public interface IngestGuard {
  IngestGuard NONE = _ -> Future.succeededFuture();

  Future<Void> check(SqlConnection connection);
}
