package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.db.ClusterRepository;
import com.indexdata.reservoir.server.db.CodeModuleRepository;
import com.indexdata.reservoir.server.db.GlobalRecordRepository;
import com.indexdata.reservoir.server.db.OaiConfigRepository;
import com.indexdata.reservoir.server.db.OaiPmhClientRepository;
import com.indexdata.reservoir.server.db.PoolConfigRepository;
import com.indexdata.reservoir.server.db.PoolInitJobRepository;
import com.indexdata.reservoir.server.db.SchemaMigrator;
import com.indexdata.reservoir.server.db.TenantDb;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;

/**
 * Per-tenant wiring of repositories and services over {@link TenantDb}. Contains no business
 * logic and no SQL.
 */
public class Storage {
  static int sqlStreamFetchSize = 50;

  private final TenantDb db;
  private final String tenant;
  private final PoolInitJobRepository poolInitJobRepository;
  private final GlobalRecordRepository globalRecordRepository;
  private final PoolConfigRepository poolConfigRepository;
  private final CodeModuleRepository codeModuleRepository;
  private final OaiPmhClientRepository oaiPmhClientRepository;
  private final OaiConfigRepository oaiConfigRepository;
  private final ClusterRepository clusterRepository;
  private final MatcherRegistry matcherRegistry;
  private final ClusteringService clusteringService;
  private final IngestService ingestService;

  /**
   * Create storage service for tenant.
   * @param vertx Vert.x handle
   * @param tenant tenant
   * @param method HTTP method for selecting read or write pool
   */
  public Storage(Vertx vertx, String tenant, HttpMethod method) {
    this.db = TenantDb.forTenant(vertx, tenant, method);
    this.tenant = tenant;
    this.poolInitJobRepository = new PoolInitJobRepository(db);
    this.globalRecordRepository = new GlobalRecordRepository(db);
    this.poolConfigRepository = new PoolConfigRepository(db);
    this.codeModuleRepository = new CodeModuleRepository(db);
    this.oaiPmhClientRepository = new OaiPmhClientRepository(db);
    this.oaiConfigRepository = new OaiConfigRepository(db);
    this.clusterRepository = new ClusterRepository(db);
    this.matcherRegistry = new MatcherRegistry(vertx, db, tenant, codeModuleRepository,
        poolConfigRepository, oaiConfigRepository);
    this.clusteringService = clustering(null);
    this.ingestService = new IngestService(db, globalRecordRepository, clusterRepository,
        clusteringService, matcherRegistry);
  }

  static String getPoolKey(HttpMethod method) {
    return TenantDb.poolKey(method);
  }

  public TenantDb db() {
    return db;
  }

  public PoolInitJobRepository poolInitJobs() {
    return poolInitJobRepository;
  }

  public GlobalRecordRepository globalRecords() {
    return globalRecordRepository;
  }

  public PoolConfigRepository poolConfigs() {
    return poolConfigRepository;
  }

  public CodeModuleRepository codeModules() {
    return codeModuleRepository;
  }

  public OaiPmhClientRepository oaiPmhClients() {
    return oaiPmhClientRepository;
  }

  public OaiConfigRepository oaiConfigs() {
    return oaiConfigRepository;
  }

  public ClusterRepository clusters() {
    return clusterRepository;
  }

  public MatcherRegistry matchers() {
    return matcherRegistry;
  }

  public ClusteringService clustering() {
    return clusteringService;
  }

  /** Clustering service that records pool initialization diagnostics (null disables them). */
  ClusteringService clustering(InitializationDiagnostics diagnostics) {
    return new ClusteringService(db, clusterRepository, globalRecordRepository, diagnostics);
  }

  public IngestService ingest() {
    return ingestService;
  }

  public String getTenant() {
    return tenant;
  }

  /**
   * Run versioned SQL migrations for this tenant and resolve any pending URL-backed code modules.
   */
  public Future<Void> init() {
    return SchemaMigrator.migrate(db)
        .compose(_ -> matcherRegistry.resolveCodeModules());
  }
}
