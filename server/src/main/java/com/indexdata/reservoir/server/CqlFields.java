package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.db.Tables;

public enum CqlFields {
  CQL_ALL_RECORDS("cql.allRecords"),
  ID("id"),
  GLOBAL_ID("globalId", Tables.GLOBAL_RECORDS, "id"),
  LOCAL_ID("localId", Tables.GLOBAL_RECORDS, "local_id"),
  POOL_ID("poolId", Tables.CLUSTER_META, "match_key_config_id"),
  MATCHKEY_ID("matchkeyId", Tables.CLUSTER_META, "match_key_config_id"),
  METHOD("method", Tables.POOL_CONFIG, "method"),
  MATCHER("matcher", Tables.POOL_CONFIG, "matcher"),
  FUNCTION("function", Tables.MODULE, "function"),
  MATCH_VALUE("matchValue", Tables.CLUSTER_VALUES, "match_value"),
  CLUSTER_ID("clusterId", Tables.CLUSTER_RECORDS, "cluster_id"),
  SOURCE_ID("sourceId", Tables.GLOBAL_RECORDS, "source_id"),
  SOURCE_VERSION("sourceVersion", Tables.GLOBAL_RECORDS, "source_version");

  private final String cqlName;
  private final String sqlTableName;
  private final String sqlColumnName;

  CqlFields(String cqlName, String sqlTableName, String sqlColumnName) {
    this.cqlName = cqlName;
    this.sqlTableName = sqlTableName;
    this.sqlColumnName = sqlColumnName;
  }

  CqlFields(String cqlName) {
    this(cqlName, null, null);
  }

  public String getCqlName() {
    return cqlName;
  }

  public String getSqlName() {
    return sqlColumnName;
  }

  public String getQualifiedSqlName() {
    return (sqlTableName != null) ? sqlTableName + "." + sqlColumnName : sqlColumnName;
  }

}
