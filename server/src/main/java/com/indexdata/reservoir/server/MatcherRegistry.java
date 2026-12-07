package com.indexdata.reservoir.server;

import com.indexdata.reservoir.module.ModuleCache;
import com.indexdata.reservoir.module.ModuleExecutable;
import com.indexdata.reservoir.module.ModuleInvocation;
import com.indexdata.reservoir.server.db.CodeModuleRepository;
import com.indexdata.reservoir.server.db.OaiConfigRepository;
import com.indexdata.reservoir.server.db.PoolConfigRepository;
import com.indexdata.reservoir.server.db.TenantDb;
import com.indexdata.reservoir.server.entity.CodeModuleEntity;
import com.indexdata.reservoir.server.entity.GlobalRecordJson;
import com.indexdata.reservoir.server.entity.PoolConfig;
import com.indexdata.reservoir.server.metrics.IngestMetrics;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Creates ingest matchers and transformers from the tenant's pool and module configuration. */
public class MatcherRegistry {
  private static final Logger log = LogManager.getLogger(MatcherRegistry.class);
  static final int MATCHVALUE_MAX_LENGTH = 600; // < 2704 / 4

  private final Vertx vertx;
  private final TenantDb db;
  private final String tenant;
  private final CodeModuleRepository codeModules;
  private final PoolConfigRepository poolConfigs;
  private final OaiConfigRepository oaiConfigs;

  MatcherRegistry(Vertx vertx, TenantDb db, String tenant, CodeModuleRepository codeModules,
      PoolConfigRepository poolConfigs, OaiConfigRepository oaiConfigs) {
    this.vertx = vertx;
    this.db = db;
    this.tenant = tenant;
    this.codeModules = codeModules;
    this.poolConfigs = poolConfigs;
    this.oaiConfigs = oaiConfigs;
  }

  /** Create the matcher for one pool. */
  Future<IngestMatcher> createIngestMatcher(PoolConfig poolConfig) {
    IngestMatcher ingestMatcher = new IngestMatcher();
    ingestMatcher.onlyPayload = poolConfig.onlyPayload();
    ingestMatcher.poolId = poolConfig.id();
    List<ModuleInvocation> invocations = poolConfig.matchers();
    if (invocations.isEmpty()) {
      return Future.failedFuture("pool config must include 'matcher'");
    }
    List<Future<ModuleExecutable>> futures = new ArrayList<>(invocations.size());
    for (ModuleInvocation invocation : invocations) {
      futures.add(codeModules.findById(db.client(), invocation.moduleName())
          .compose(entity -> {
            if (entity.isEmpty()) {
              return Future.failedFuture(
                  "Module '" + invocation.moduleName()
                      + "' does not exist for '" + invocation + "'");
            }
            return ModuleCache.getInstance().lookup(tenant, entity.get())
                .<ModuleExecutable>map(module -> new ModuleExecutable(module, invocation, vertx));
          }));
    }
    return Future.all(futures).map(results -> {
      ingestMatcher.moduleExecutables = new ModuleExecutable[results.size()];
      for (int i = 0; i < results.size(); i++) {
        ingestMatcher.moduleExecutables[i] = results.resultAt(i);
      }
      return ingestMatcher;
    });
  }

  /** Create matchers for all pools that are updated on ingest. */
  Future<List<IngestMatcher>> createIngestMatchers(List<PoolConfig> pools) {
    List<Future<IngestMatcher>> futures = new ArrayList<>();
    for (PoolConfig poolConfig : pools) {
      if (poolConfig.isManualUpdate()) {
        continue;
      }
      futures.add(createIngestMatcher(poolConfig));
    }
    return Future.all(futures).map(composite -> {
      List<IngestMatcher> ingestMatchers = new ArrayList<>(composite.size());
      for (int i = 0; i < composite.size(); i++) {
        ingestMatchers.add(composite.resultAt(i));
      }
      return ingestMatchers;
    });
  }

  /** Matchers for all pools that are updated on ingest. */
  Future<List<IngestMatcher>> availableIngestMatchers() {
    return poolConfigs.findAll(db.client()).compose(this::createIngestMatchers);
  }

  /** Run one pool's matcher on a global record (JSON as passed to matcher modules). */
  static Future<MatcherResult> runMatcher(IngestMatcher ingestMatcher,
      IngestMetrics ingestMetrics, JsonObject globalRecord) {
    MatcherResult result = new MatcherResult();
    result.poolId = ingestMatcher.poolId;
    result.keys = new HashSet<>();
    var startTime = System.nanoTime();
    if (ingestMatcher.moduleExecutables != null) {
      JsonObject matcherInput = ingestMatcher.onlyPayload
          ? globalRecord.getJsonObject(GlobalRecordJson.PAYLOAD) : globalRecord;
      List<Future<Collection<String>>> futures = new ArrayList<>();
      for (ModuleExecutable executable : ingestMatcher.moduleExecutables) {
        futures.add(executable.executeAsCollection(matcherInput));
      }
      return Future.all(futures)
          .map(results -> {
            for (int i = 0; i < results.size(); i++) {
              Collection<String> values = results.resultAt(i);
              values.forEach(k -> result.keys.add(k.length() > MATCHVALUE_MAX_LENGTH
                  ? k.substring(0, MATCHVALUE_MAX_LENGTH) : k));
            }
            ingestMetrics.recordMatcher(System.nanoTime() - startTime, TimeUnit.NANOSECONDS);
            return result;
          });
    }
    return Future.succeededFuture(result);
  }

  /** Run all matchers on a global record; results are in matcher order. */
  static Future<List<MatcherResult>> runMatchers(List<IngestMatcher> ingestMatchers,
      IngestMetrics ingestMetrics, JsonObject globalRecord) {
    List<Future<MatcherResult>> futures = new ArrayList<>(ingestMatchers.size());
    for (IngestMatcher ingestMatcher : ingestMatchers) {
      futures.add(runMatcher(ingestMatcher, ingestMetrics, globalRecord));
    }
    return Future.all(futures).map(cf -> {
      List<MatcherResult> results = new ArrayList<>(cf.size());
      for (int i = 0; i < cf.size(); i++) {
        results.add(cf.resultAt(i));
      }
      return results;
    });
  }

  /** Resolve URL-backed code modules that have no script yet. Failures are logged only. */
  Future<Void> resolveCodeModules() {
    return codeModules.findAll(db.client())
        .compose(modules -> {
          Future<Void> result = Future.succeededFuture();
          for (CodeModuleEntity cm : modules) {
            if (cm.hasScript()) {
              continue;
            }
            if (!cm.hasUrl()) {
              log.warn("Code module '{}' has no URL to resolve", cm.id());
              continue;
            }
            result = result
                .compose(_ -> CodeModuleResolver.resolve(vertx, cm)
                        .compose(resolved -> codeModules.update(db.client(), resolved)
                            .mapEmpty()),
                    e -> {
                      log.warn("Failed to resolve code module '{}': {}", cm.id(), e.getMessage());
                      return Future.succeededFuture();
                    });
          }
          return result;
        });
  }

  /** Transformer for a module invocation. */
  Future<ModuleExecutable> getTransformer(ModuleInvocation invocation) {
    return codeModules.findById(db.client(), invocation.moduleName())
        .compose(entity -> {
          if (entity.isEmpty()) {
            return Future.failedFuture("Transformer module '"
                + invocation.moduleName() + "' not found");
          }
          return ModuleCache.getInstance().lookup(tenant, entity.get())
              .<ModuleExecutable>map(mod -> new ModuleExecutable(mod, invocation, vertx));
        });
  }

  /** OAI-PMH transformer from the OAI configuration; null when none is configured. */
  Future<ModuleExecutable> getTransformerOai() {
    return oaiConfigs.find(db.client())
        .compose(oaiCfgOpt -> {
          if (oaiCfgOpt.isEmpty()) {
            return Future.succeededFuture(null);
          }
          String transformerProp = oaiCfgOpt.get().getString("transformer");
          if (transformerProp == null) {
            return Future.succeededFuture(null);
          }
          return getTransformer(ModuleInvocation.parse(transformerProp));
        });
  }
}
