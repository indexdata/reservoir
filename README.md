# Reservoir

Copyright (C) 2025-2026 Index Data ApS

This software is distributed under the terms of the
GNU Affero General Public License version 3.0
See the file "[LICENSE](LICENSE)" for more information.

This software was previously hosted at
[github.com/folio-org/mod-reservoir](https://github.com/folio-org/mod-reservoir), which
is now archived. The original repository was distributed under the Apache
License 2.0, which is the default license for repositories in the FOLIO
organization. While developed within the FOLIO GitHub organization, this
software was never formally accepted as part of the FOLIO project.
The license change to AGPL v3 has been consented to by all contributors to this project.

## Introduction

A service that provides a clustering storage of metadata for Data Integration purposes.
Optimized for fast storage and retrieval performance.

This project has two subprojects:

* `util` -- A library with utilities to convert and normalize XML, JSON and MARC.
* `server` -- The reservoir storage server. This is the FOLIO module: mod-reservoir

## Compilation

Requirements:

* Java 25, preferably GraalVM at version defined by `graalvm.version` in `pom.xml`
* Maven 3.9.x
* Docker (unless `-DskipTests` is used)

It is easiest to use [sdkman](https://sdkman.io):

    curl -s "https://get.sdkman.io" | bash
    . $HOME/.sdkman/bin/sdkman-init.sh
    sdk install java 25.0.5.1-graal
    sdk install maven

Otherwise, you'll need to install everything manually and set `JAVA_HOME`:

   * Linux: `export JAVA_HOME=$(readlink -f /usr/bin/javac | sed "s:bin/javac::")`
   * macOS: `export JAVA_HOME=$(/usr/libexec/java_home -v 25)`

Then build reservoir with:

    mvn package

If you choose to use another JVM than GraalVM, compile with:

    mvn -Pregular-jvm package

## Native image

For this to work, GraalVM *must* be used. Build with `native` profile:

    mvn -Pnative package

One binary is created when using the native profile:

    server/target/reservoir-native

## Running the server

You will need Postgres 12 or later.

You can create an empty database and a user with, e.g.:

```
sudo -u postgres psql
# CREATE DATABASE folio_modules;
# CREATE USER folio WITH CREATEROLE PASSWORD 'folio';
# GRANT ALL PRIVILEGES ON DATABASE folio_modules TO folio;
```

`CREATEROLE` allows Reservoir to create tenant roles and drop them when a tenant's
data is purged. The `#` prefixes above represent the psql prompt.

The server's database connection is then configured by setting environment variables:
`DB_HOST`, `DB_PORT`, `DB_USERNAME`, `DB_PASSWORD`, `DB_DATABASE`,
`DB_MAXPOOLSIZE`, `DB_RECONNECTATTEMPTS`, `DB_RECONNECTINTERVAL`, `DB_SERVER_PEM`.

For a description refer to the
[`DB_` environment variables](https://github.com/folio-org/raml-module-builder#environment-variables)
section of RMB.

If using GraalVM java, start the server with:

```
java -Dport=8081 \
  --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
  -jar server/target/reservoir-server-fat.jar
```

If using regular JVM, you must pass additional arguments to embed the Graal JS compiler:

```
java -Dport=8081 \
  --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
  --upgrade-module-path=server/target/compiler \
  -XX:+UnlockExperimentalVMOptions -XX:+EnableJVMCI \
  -jar server/target/reservoir-server-fat.jar
```

If you see warnings about polyglot engine using a fallback runtime, ensure
that you have compiled Reservoir with `-Pregular-jvm`.

## Pool initialization diagnostics

Initialization metrics are enabled whenever the Micrometer backend is enabled (see
[Server metrics](#server-metrics)), for both synchronous and asynchronous initialization.
They do not apply to normal ingest. A final summary with tenant/pool/job context is
logged for each execution when metrics or diagnostics are enabled.

Periodic diagnostic summaries and sampled EXPLAIN plans are disabled by default.
Configure these environment variables on Reservoir before starting it:

| Variable | Default | Meaning |
| --- | --- | --- |
| `RESERVOIR_INIT_DIAGNOSTICS` | `false` | Enable periodic timing summaries and allow plan sampling with `true`. |
| `RESERVOIR_INIT_SUMMARY_EVERY` | `5000` | Log cumulative timings every N processed records, plus a final summary. |
| `RESERVOIR_INIT_EXPLAIN_MAX` | `0` | Maximum sampled lookup plans per initialization execution; zero disables plans. |
| `RESERVOIR_INIT_EXPLAIN_EVERY` | `5000` | Sample the first record, then every N records, when that record performs a lookup. |

For example, enable timings and at most 20 plans:

```sh
export RESERVOIR_INIT_DIAGNOSTICS=true
export RESERVOIR_INIT_EXPLAIN_MAX=20
export RESERVOIR_INIT_EXPLAIN_EVERY=5000
```

Start Reservoir with this environment, initialize a fresh pool, wait for completion,
and collect INFO logs containing `Pool initialization diagnostics` and
`Pool initialization plan`. Each JSON entry identifies tenant, pool and execution/job.
Invalid numeric settings fall back to their documented defaults with a warning.
Setting plan options alone does not enable diagnostics.

Summaries include a histogram of matcher key counts and per-stage calls, total/mean/max
milliseconds, failures, and SQL rows returned or affected. Lookup timings are grouped
by key count. `merge.values` and `merge.records` show how often clusters were merged
and how many rows were moved. Matcher timings include all configured matcher invocations.
Async `fetch` measures batch reads; sync `fetch.wait` measures waiting for streamed rows.
Async `acquire.begin` includes connection acquisition and transaction start;
`transaction.finish` includes commit/rollback and connection release. Sync commits are
reported as `commit`. Async `batch` is inclusive of all stages and diagnostic overhead:
do not add it to the individual stage totals. All timings are application elapsed
time, including network and callback scheduling, not database CPU time.

The following initialization metrics are exposed to Prometheus:

| Metric | Labels | Meaning |
| --- | --- | --- |
| `reservoir_initialization_stage_duration_seconds` | `stage`, `outcome` | Stage timer with count, sum, max and histogram buckets; outcome is `success` or `failure`. |
| `reservoir_initialization_record_attempts_total` | `outcome` | Finished record attempts, including attempts whose transaction later rolls back. |
| `reservoir_initialization_rows_total` | `stage` | Rows returned or affected by instrumented SQL statements, including rolled-back work. |
| `reservoir_initialization_keys_per_record` | none | Matcher key-count histogram with fixed upper bounds: 0.5 (zero keys), 1, 2, 5, 10, 20, 50, 100, 250, 500, 1000, and +Inf. |
| `reservoir_initialization_clusters_found_total` | none | Clusters found during attempted record processing. |

Metrics aggregate across tenants, pools and jobs, with no identifiers as labels.
Lookup stages use the fixed label `lookup`; exact key counts remain in summary logs.
For example, `rate(reservoir_initialization_record_attempts_total[5m])` shows attempted
throughput, and stage timer sums divided by counts show mean latency.
Record success means processing succeeded **before commit**, not committed progress;
use the asynchronous job's `totalRecords` for persisted progress. These counters may
include retries after a rollback or restart. There is no successful-job counter:
async `stopped` in the final log can mean completion, cancellation or loss of claim.
Plan sampling still requires `RESERVOIR_INIT_DIAGNOSTICS=true` and a positive
`RESERVOIR_INIT_EXPLAIN_MAX`, independently of the metrics backend.

Plans use `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON)` on the lookup SELECT
with its parameters and transaction, before cluster writes. This executes an extra
SELECT; its overhead is recorded as `explain`.
No modifying query is replayed. An explain error fails the transaction and is reported
as an initialization error; Vert.x transactions cannot recover from SQL errors using
a savepoint. Use timings alone (`RESERVOIR_INIT_EXPLAIN_MAX=0`) to avoid extra SQL.
Plans can contain match values in index conditions. A separate EXPLAIN can use a
different plan from the ordinary cached prepared statement and warm its buffers;
use PostgreSQL `auto_explain` if the actual statement's plan is needed.

Counters and plan budgets are in memory, scoped to one execution. Resuming an async
job after a process failure starts new counters and a new plan budget. As with the
metrics above, progress counts include work that may later roll back, and a final
async status of `stopped` does not tell completion from cancellation; consult the job
API for committed progress and the outcome. Synchronous initialization reports
`not_found` when the pool is missing (HTTP 404), `completed` on success, and `failed`
on error.

To compare initialization performance on two datasets, initialize a fresh pool for
each with the same matcher revision, and keep the final summaries and sampled plans
from both runs.

## Running without Okapi

It is possible to run Reservoir without Okapi by defining environment variable
`TENANT_DEFAULT` with a value of the tenant. This will allow accessing the Reservoir
services without supplying Okapi HTTP headers such as `X-Okapi-Tenant`.
In this mode, when launching the application the server will also prepare DB tables.

If the module tenant API is not used, the database schema for the tenant must
be created manually.

Reservoir assumes that schema `<tenant>_mod_reservoir` is available. So
in the case of tenant `default`, the preparation can be achieved with:

```
sudo -u postgres psql -d folio_modules
# CREATE ROLE reservoir NOLOGIN;
# GRANT reservoir TO folio;
# CREATE SCHEMA default_mod_reservoir AUTHORIZATION reservoir;
```

Example with GraalVM launch where the tenant is `default`. Observe the info message
to confirm that indeed the property has been read correctly.

```
DB_USERNAME=folio \
DB_PASSWORD=folio \
DB_DATABASE=folio_modules \
TENANT_DEFAULT=default \
java -Dport=8081 --enable-native-access=ALL-UNNAMED \
   --sun-misc-unsafe-memory-access=allow \
   -jar server/target/reservoir-server-fat.jar
16:49:25 [] [] [] [] INFO  MainVerticle         Starting reservoir-server X.Y.Z <git-sha>
16:49:25 [] [] [] [] INFO  MainVerticle         Listening on port 8081
16:49:25 [] [] [] [] INFO  MainVerticle         Tenant default: default
```

Refer to [docker-compose.yml](docker-compose.yml) for a minimal setup that runs Reservoir and Postgres locally (without Okapi).

Start with:

    docker compose up --build

Reservoir can be accessed at http://localhost:8081.
Postgres is exposed on localhost:25432 (user/password/db: folio/folio/folio).

## Running with Docker

If you feel adventurous and want to run Reservoir in a Docker container, build the container first:

```
docker build -t reservoir-jit:latest -f Dockerfile-jit .
```

To build and smoke-test the JIT image (requires Docker Compose v2, curl and jq):

```sh
bash tests/docker-jit-smoke.sh
```

The test starts an isolated PostgreSQL database and Reservoir, requires five
consecutive successful `/healthz` responses, initializes a tenant, and uploads a
three-record MARC-8 fixture. It verifies the stored records and converted Unicode
text, then removes the containers and database. On failure it prints container logs.
To test an image already built, pass its tag, for example
`bash tests/docker-jit-smoke.sh reservoir-jit:latest`.
This test also runs in the `mvn-verify` workflow for pull requests and master pushes.

The JIT image uses `scratch` with shared libraries collected from the GraalVM build
image. It starts Java directly and retains JVM environment options, a non-root
user, writable home and temporary directory, CA certificates and timezones.

JAR minimization is enabled by default. Add `--build-arg SHADE_MINIMIZE_JAR=false`
to disable it.
The smoke test also runs the bundled `JitRuntimeProbe` class in the same image.
It checks user lookup, writable directories, timezone rules, Java DNS resolution
of `postgres`, TLS, native Netty libraries and synchronous GraalJS compilation.
The self-signed TLS keystore in `tests/probe-tls.p12` is mounted read-only for the
probe and is not included in the image. These checks need no public services.

CI builds one JIT image and runs the capability and ingest checks against it.
The image contains no shell, Python or package manager. A short inline `ldd` step collects
OS dependencies of the custom JVM, without extracting or scanning JNI libraries
from the JAR. The runtime test checks the native libraries used by Reservoir;
new native dependencies may require additional OS libraries. Copied OS package
versions and licenses are recorded under `/usr/share`.

To build the native image instead:

```
docker build -t reservoir-native:latest -f Dockerfile-native .
```

And run with the server port exposed (`8081` by default):

```
docker run -e DB_HOST=host.docker.internal \
  -e DB_USERNAME=folio \
  -e DB_PASSWORD=folio \
  -e DB_DATABASE=folio_modules \
  -p 8081:8081 --name reservoir reservoir-native:latest
```

**Note**: The magic host `host.docker.internal` is required to access the DB and may be only available in Docker Desktop.
If it is not defined you can specify it by passing `--add-host=host.docker.internal:<docker bridge net IP>` to the run command.

**Note**: The `docker build` and `docker run` commands above also work unchanged with [Colima](https://github.com/abiosoft/colima).

The JIT image configures container-optimized JVM defaults in `JAVA_TOOL_OPTIONS`:
Java 25 compact object headers (`-XX:+UseCompactObjectHeaders`), cgroup memory awareness (`-XX:MaxRAMPercentage=70.0`),
fail-fast on OOM (`-XX:+ExitOnOutOfMemoryError`), G1 string deduplication (`-XX:+UseStringDeduplication`),
and DNS cache TTL (`-Dsun.net.inetaddr.ttl=30`).
Use `JDK_JAVA_OPTIONS` to override selected defaults, for example:

```sh
docker run -e JDK_JAVA_OPTIONS="-XX:MaxRAMPercentage=55.0 -XX:-UseCompactObjectHeaders" \
  reservoir-jit:latest
```

The Helm chart accepts the same setting through its `env` map:

```yaml
env:
  JDK_JAVA_OPTIONS: "-XX:MaxRAMPercentage=55.0 -XX:-UseCompactObjectHeaders"
```

For these JVM settings, precedence is `JAVA_TOOL_OPTIONS`, then `JDK_JAVA_OPTIONS`,
then explicit Java command-line arguments. The required GraalVM flags
`--sun-misc-unsafe-memory-access=allow` and `--enable-native-access=ALL-UNNAMED`
are passed directly in the entrypoint. The old `DEFAULT_JAVA_OPTS`, `JAVA_OPTS`
and `GRAAL_OPTS` variables are no longer interpreted by the JIT images;
move custom options to `JDK_JAVA_OPTIONS`.

Reservoir listens on port `8081` by default. To change it, set the environment
variable `HTTP_PORT`, which is the easiest way in a container, or the system property
`http.port` (the examples above use its legacy name, `-Dport`). System properties and
JSON configuration (`http.port` or `port`) take precedence over `HTTP_PORT`. If you
change the port, change the `-p` mapping of `docker run` to match.

**Note on image licensing**: The default JIT Docker image published from this repository uses _Oracle GraalVM_
and therefore includes components licensed under Oracle's
[GraalVM Free Terms and Conditions (GFTC)](https://www.oracle.com/downloads/licenses/graal-free-license.html)
(included in the image under `/graalvm-license`).

These components are **not covered by this project's AGPL license** and are redistributed
under Oracle’s terms. Users of this image must comply with those terms.

If you prefer a fully open-source distribution, you can use _GraalVM Community Edition_
(which is licensed under GPLv2 with the Classpath Exception).

To build a CE-based image, pass:

```
--build-arg GRAALVM_IMAGE=ghcr.io/graalvm/jdk-community:25
```

to the Docker build.

GraalVM CE may have slightly different performance characteristics compared to Oracle GraalVM.

## Installing with Helm

A Helm chart is published to the GitHub packages repository to simplify installation on Kubernetes. The chart uses the GraalVM JIT image by default.

You can install the chart to your current cluster context with:

```
helm install my-reservoir oci://ghcr.io/indexdata/charts/reservoir \
  -n my-namespace \
  --set envSecretRefs="{my-db-config-secrets}" \
  --devel
```

where:
* `my-reservoir` is the name of your instance (release name),
* `my-namespace` is the cluster namespace
* `my-db-config-secrets` is the name of the secret that holds the DB config

Only master branch charts are published (hence `--devel`). The chart uses the [okapi-hooks](https://github.com/indexdata/okapi-hooks)
sub-chart, disabled by default, to allow registration for selected Okapi tenants.
See [values.yaml](chart/values.yaml) for details.

## Server metrics

Reservoir can produce Prometheus and JMX metrics. Prometheus metrics are exposed on the path `/metrics` and port `PORT` if the `-Dmetrics.prometheus.port=PORT` option is specified.

In addition to the standard [vert.x metrics](https://vertx.io/docs/vertx-micrometer-metrics/java/#_vert_x_core_metrics), Reservoir exposes:

* counter `reservoir_records_ingested_total` with labels `source_id` and `result` (`ignored`, `inserted`, `deleted`, `updated`)
* timer `reservoir_ingestion_duration_seconds` with labels `source_id` and `phase` (`matcher`, `storing`, `parsing`)

JMX metrics are exposed for domain `reservoir` if `-Dmetrics.jmx=true` option is specified.

## Ingest record files

The endpoint `/reservoir/upload` allows uploading files via HTTP `PUT` and `POST`.

Currently, two formats are supported.

 * MARC/ISO2709 concatenated records, triggered by Content-Type `application/octet-stream`.
 * MARCXML collection, triggered by Content-Type `application/xml` or `text/xml`.

The following query parameters are recognized:

 * `sourceId`: required parameter for specifying the source identifier.
 * `sourceVersion`: optional parameter for specifying source version
    (default is 1)
 * `fileName`: optional parameter for specifying the name of the uploaded file
 * `localIdPath`: optional parameter for specifying where to find local identifier
    (default is `$.marc.fields[*].001`)
 * `xmlFixing`: optional boolean parameter, if `true` an attempt is made to remove invalid characters (e.g. control chars)
    from the XML input, `false` by default

These query parameters are for debugging and performance testing only:

 * `ingest` optional boolean parameter to determine whether ingesting is to take place (default `true`)
 * `raw` optional boolean parameter to determine whether to just pipe the stream (default `false`)

Note that this endpoint expects granular permissions for ingesting records from a particular source:

 * `reservoir-upload.source.*` to ingest records from a specific source, where `*` symbol must be replaced
    by the `sourceId` parameter
 * `reservoir-upload.all-sources` to ingest data for any source (admin permission).

 These permissions are enforced not by Okapi but by Reservoir directly and hence must be specified through
 the `X-Okapi-Permissions` header if the request is performed directly against the module. This is achieved
 by adding `-H'X-Okapi-Permissions:["reservoir-upload.all-sources"]'` switch to the curl commands below.

For uploading ISO2709 (binary MARC) use:

```
  curl -HX-Okapi-Tenant:$OKAPI_TENANT \
    -T records.mrc $OKAPI_URL/reservoir/upload?sourceId=BIB1
```

Note: curl's `-T` is a shorthand for `--upload-file` and uses `PUT` for uploads,
no `Content-Type` is set by curl which Reservoir treats the same as `application/octet-stream`.

For uploading MARCXML:

```
  curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Type:text/xml \
    -T records100k.xml $OKAPI_URL/reservoir/upload?sourceId=BIB1
```

In order to send `gzip` compressed files use:

```
  curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Encoding:gzip \
   -T records.mrc.gz $OKAPI_URL/reservoir/upload?sourceId=BIB1
```

or apply compression on the fly:

```
  cat records.mrc | gzip | curl -HX-Okapi-Tenant:$OKAPI_TENANT \
    -HContent-Encoding:gzip -T - $OKAPI_URL/reservoir/upload?sourceId=BIB1
```

Avoid using curl's alternative with `--data-binary @...` for large files as it buffers the entire file and may result in out of memory errors.

## Ingest via multipart/form-data

An alternative to the method above is uploading with `multipart/form-data` content type at `/reservoir/upload` endpoint.

Only the named form input `records` is recognized; other form inputs are ignored.

For example to ingest a set of MARCXML records via curl from sourceId `BIB1`:

```
  curl -HX-Okapi-Tenant:$OKAPI_TENANT -Frecords=@records100k.xml $OKAPI_URL/reservoir/upload?sourceId=BIB1
```

This approach does not allow for `gzip` compression but is simpler to integrate with a regular browser.

## Ingest via an embedded upload form

Reservoir comes with a simple HTML/JS file upload form that can be accessed by a browser at:
(when running Reservoir locally)

```
  http://localhost:8081/reservoir/upload-form
```

When running behind Okapi you need to use the `invoke` URL:

```
  http://$OKAPI_URL/_/invoke/tenant/$OKAPI_TENANT/reservoir/upload-form/
```

in order to pass the tenant identifier (trailing slash is important).

## Configuring matchers

Records in Reservoir are clustered according to rules expressed in a `matcher`. Matchers
can be implemented using `jsonpath`, for simple matching rules, or `javascript` for arbitrary
complexity.

See further information about [matchers](https://github.com/indexdata/reservoir-scripts)
and [operations documentation](docs/ops/README.md).

To configure a matcher, first load an appropriate code module, e.g. a simple `jsonpath`
module with a matcher that works for __MARC-in-JSON__ payload could be defined like this:

```
cat title-matcher.json
{
  "id": "title-matcher",
  "type": "jsonpath",
  "script": "$.marc.fields[*].245.subfields[*].a"
}
```

Post it to the server with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-type:application/json \
 $OKAPI_URL/reservoir/config/modules -d @title-matcher.json
```

Next, create a pool and reference this matcher to apply the method for clustering:

```
cat title-pool.json
{
  "id": "title",
  "matcher": "title-matcher",
  "update": "ingest"
}
```

Post the pool configuration to the server with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-type:application/json \
 $OKAPI_URL/reservoir/config/pools -d @title-pool.json
```

and start initializing the pool (background job) for this config using
`POST /reservoir/config/pools/{id}/initializations`, which replaces the deprecated
`PUT /reservoir/config/pools/{id}/initialize` endpoint:

```
job=$(curl -fsS -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Type:application/json -d'{}' \
  $OKAPI_URL/reservoir/config/pools/title/initializations | jq -r '.id')
```

Inspect job status:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT $OKAPI_URL/reservoir/config/pools/title/initializations/$job
```

If `status` is `idle`, the job is finished. If an `error` property is present, an error
occurred during the initialization of the pool.

Now, you can retrieve individual record clusters from this pool with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT $OKAPI_URL/reservoir/clusters?poolId=title
```

The deprecated `/reservoir/config/matchkeys` endpoint, `matchkeyid` query parameter,
`matchkeyId` CQL field, and `matchKeys` pool-list response remain supported for compatibility.

Obviously, matcher configuration must be aligned with the format of stored records.

Multiple matcher modules can contribute keys to the same pool by separating their module
invocations with commas, for example `"matcher": "isbn-matcher,issn-matcher::matchkey"`.
Reservoir combines the keys returned by all configured matchers before clustering. A single
matcher continues to use the same configuration format as before.

Reservoir ships with a JS module that implements the `goldrush` matching
algorithm from coalliance.org.

```
cat js/matchkeys/goldrush/goldrush-conf.json
{
  "id": "goldrush-matcher",
  "type": "javascript",
  "url": "https://raw.githubusercontent.com/indexdata/reservoir/master/js/matchkeys/goldrush/goldrush.mjs"
}
```

Load it with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-type:application/json \
 $OKAPI_URL/reservoir/config/modules -d @js/matchkeys/goldrush/goldrush-conf.json
```

And create a corresponding pool with:

```
cat goldrush-pool.json
{
  "id": "goldrush",
  "matcher": "goldrush-matcher::matchkey",
  "update": "ingest"
}
```
post:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-type:application/json \
 $OKAPI_URL/reservoir/config/pools -d @goldrush-pool.json
```

## OAI-PMH client

The OAI-PMH client runs in the server. It is an alternative to
uploading record files (see [Ingest record files](#ingest-record-files)).
Commands are sent to the server to initiate the client operations.

### OAI-PMH client configuration

The OAI-PMH client is configured by posting simple JSON configuration.
The identifier `id` is user-defined and given in the initial post.
Example with identifier `us-mdbj` below:

```
export OKAPI_TENANT=diku
export OKAPI_URL=http://localhost:8081
cat oai-us-mdbj.json
{
  "id": "us-mdbj",
  "set": "397",
  "sourceId": "US-MDBJ",
  "url": "https://pod.stanford.edu/oai",
  "metadataPrefix": "marc21",
  "headers": {
    "Authorization": "Bearer ey.."
  }
}
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Type:application/json -XPOST \
   -d@oai-us-mdbj.json $OKAPI_URL/reservoir/pmh-clients
```

In this case, all ingested records from the client are given the source identifier `US-MDBJ`.

See [schema](server/src/main/resources/openapi/schemas/oaiPmhClient.json) for more information.

This configuration can be inspected with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  $OKAPI_URL/reservoir/pmh-clients/us-mdbj
```

Start a job with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -XPOST \
  $OKAPI_URL/reservoir/pmh-clients/us-mdbj/start
```

Start all jobs with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -XPOST \
  $OKAPI_URL/reservoir/pmh-clients/_all/start
```

Starting an already active job leaves its worker running. Each client has one renewable five-minute
lease. After a worker crashes, a start or status request (including `_all`) can reclaim an expired
lease and resume the saved checkpoint. Status requests do not start idle jobs.

Stop a running job before changing its configuration; updating a running job returns HTTP 409.
Stopping waits for record transactions already in progress and prevents the old worker from writing
further records or job state. Checkpoints are saved after a complete response, so restarting after
an interruption can replay records from that response. Record counts can therefore include replays.

Each job will continue until the server returns error or returns no resumption token. The `from`
property of the configuration is populated with latest datestamp in records received. This enables
the client to repeat the job again at a later date to fetch updates from `from` to now (unless `until` is
specified).

Get status for a job with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  $OKAPI_URL/reservoir/pmh-clients/us-mdbj/status
```

Get status for all jobs with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  $OKAPI_URL/reservoir/pmh-clients/_all/status
```

Stop a job with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -XPOST \
  $OKAPI_URL/reservoir/pmh-clients/us-mdbj/stop
```

Stop all jobs with:
```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -XPOST \
  $OKAPI_URL/reservoir/pmh-clients/_all/stop
```

## OAI-PMH server

The path prefix for the OAI server is `/reservoir/oai` and requires no access permissions.

The following OAI-PMH verbs are supported by the server: `ListIdentifiers`, `ListRecords`, `GetRecord`, `Identify`.

At this stage, only `metadataPrefix` with value `marcxml` is supported. This
parameter can be omitted, in which case `marcxml` is assumed.

Each Reservoir cluster corresponds to an OAI-PMH record and each pool corresponds to an OAI `set`.

For example, to initiate a harvest of "title" clusters:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT "$OKAPI_URL/reservoir/oai?verb=ListRecords&set=title"
```

and to retrieve a particular OAI-PMH record (Reservoir cluster):

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  "$OKAPI_URL/reservoir/oai?verb=GetRecord&identifier=oai:<cluster UUID>"
```

Since no permissions are required for `/reservoir/oai`, the endpoint can be accessed without the need for
the `X-Okapi-Tenant` and `X-Okapi-Token` headers using the invoke feature of Okapi:

```
curl "$OKAPI_URL/_/invoke/tenant/$OKAPI_TENANT/reservoir/oai?set=title&verb=ListRecords"
```
Note: this obviously only works if Okapi is proxying requests to the module

The OAI server delivers 1000 identifiers/records at a time. This limit can be
increased with a non-standard query parameter `limit`. The service returns resumption token
until the full set is retrieved.

The OAI-PMH server returns MARCXML and expects that the payload provides MARC-in-JSON format under the `marc` key.

## SRU server

Clustered records can also be accessed via SRU at URI prefix `/reservoir/sru`.
By default the cluster identifier is searchable by specifying CQL field `rec.id` and the returned
record content is same as for OAI's `verb=GetRecord`, that is `marcxml`, but wrapped in SRU 2.0 XML
envelope instead. For example:


```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  "$OKAPI_URL/reservoir/sru?query=rec.id%3D<cluster UUID>"
```

(`%3D` is the encoded `=` part of the query parameter value)

It is not necessary to specify the pool for this single cluster lookup because the cluster ID is
unique across all pools.

The match key value itself can also be made searchable by a custom CQL field for a given pool.

For example if the match key value is an ISBN/ISSN number, the following pool could be used:

```
cat isxn-pool.json
{
  "id": "isxn",
  "matcher": "isxn-matcher::matchkey",
  "cql": {
    "isbn": "isxn-matcher::normIsbn",
    "issn": "isxn-matcher::normIssn"
  },
  "update": "ingest"
}
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-type:application/json \
  $OKAPI_URL/reservoir/config/pools -d @isxn-pool.json
```

The matcher `matchkey` function returns ISBN/ISSN identifier for a MARC record.
For an example of an `isxn` matcher module implementation, refer to [js/matchers/isxn](https://github.com/indexdata/reservoir-scripts/tree/main/js/matchers/isxn/).
The `cql` section is used purely for searching and lists the two CQL fields as well
as a search term normalizing function. With this in place and the `isxn` pool
properly initialized, an SRU search such as the following is supported.


```
curl -HX-Okapi-Tenant:$OKAPI_TENANT \
  "$OKAPI_URL/reservoir/sru?query=isbn%3D<isbn>"
```

## Transformers

Payloads can be converted or normalized using JavaScript Transformers during export.

See further information about [transformers](https://github.com/indexdata/reservoir-scripts/blob/main/js/README.md#transformers).

Example transformer:

```
cat js/transformers/marc-transformer.mjs
        export function transform(clusterStr) {
          let cluster = JSON.parse(clusterStr);
          let recs = cluster.records;
          //merge all marc recs
          const out = {};
          out.leader = 'new leader';
          out.fields = [];
          for (let i = 0; i < recs.length; i++) {
            let rec = recs[i];
            let marc = rec.payload.marc;
            //collect all marc fields
            out.fields.push(marc.fields);
            //stamp with custom 999 for each member
            out.fields.push(
              {
                '999' :
                {
                  'ind1': '1',
                  'ind2': '0',
                  'subfields': [
                    {'i': rec.globalId },
                    {'l': rec.localId },
                    {'s': rec.sourceId }
                  ]
                }
              }
            );
          }
          return JSON.stringify(out);
}
```

Transformers just like matchers are `code modules` and the above marc transformer
can be installed with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Type:application/json \
  $OKAPI_URL/reservoir/config/modules -d @js/transformers/marc-transformer.json
```

and enabled for the OAI-PMH server with:

```
curl -HX-Okapi-Tenant:$OKAPI_TENANT -HContent-Type:application/json \
  -XPUT $OKAPI_URL/reservoir/config/oai -d'{"transformer":"marc-transformer::transform"}'
```

If a transformer is modified to produce a different result for a particular source,
the clusters that include records from this source should be marked for re-export by having their datestamps updated.
This can be achieved with the following call:

```
curl -G -HX-Okapi-Tenant:$OKAPI_TENANT $OKAPI_URL/reservoir/clusters/touch \
  --data-urlencode "query=poolId = title AND sourceId = BIB1" -XPOST
```

## Hosting notes

Harvest operations against slow OAI-PMH servers may take a long time and appear idle which can cause timeouts in NAT gateways or firewalls.

Reservoir enables _TCP keepalive_ for client sockets in an attempt to work around OAI-PMH idle resets. The following values are used:

  * `tcp_keepalive_idle` `45s`
  * `tcp_keepalive_interval` `45s`
  * `tcp_keepalive_count` (default, 9)

which are below the default idle timeout values (~300s).

Similarly, certain Reservoir API operations, including:

  * `/clusters/?poolId={name}&count=exact`

are database heavy and may take a long time. Such requests may be considered idle by the front load-balancer
or ingress controller and require tuning of the timeout values.

For pool initialization, use `POST /reservoir/config/pools/{id}/initializations`
to start a background job and poll `GET /reservoir/config/pools/{id}/initializations/{jobId}`
for completion, avoiding a long-running initialization request.

Specifically, for NGINX it is recommended that the read timeout is increased beyond the default 60s:

```
proxy_read_timeout 600s
```

Additionally to allow uploading large files, it is a good idea to disable request buffering in NGINX and
increase the max size:

```
proxy_request_buffering off
client_max_body_size 10G
```

In `ingress-nginx` the following annotations should be used:

```
    nginx.ingress.kubernetes.io/proxy-body-size: 10G
    nginx.ingress.kubernetes.io/proxy-read-timeout: "600"
    nginx.ingress.kubernetes.io/proxy-request-buffering: "off"
```

## Additional information

### Issue tracker

See project [RSRVR](https://index-data.atlassian.net/jira/software/c/projects/RSRVR/issues).

### ModuleDescriptor

See the [ModuleDescriptor](descriptors/ModuleDescriptor-template.json)
for the interfaces that this module requires and provides, the permissions,
and the additional module metadata.

### API documentation

API descriptions:

 * [Reservoir](server/src/main/resources/openapi/reservoir.yaml)
 * [Reservoir upload](server/src/main/resources/openapi/upload.yaml)
 * [SRU](server/src/main/resources/openapi/sru.yaml)
 * [OAI-PMH](server/src/main/resources/openapi/oai.yaml)
 * [Schemas](server/src/main/resources/openapi/schemas/)

Generated API documentation:
 * [Reservoir](https://s3.amazonaws.com/indexdata-docs/api/reservoir/reservoir.html)
 * [Reservoir upload](https://s3.amazonaws.com/indexdata-docs/api/reservoir/upload.html)
 * [SRU](https://s3.amazonaws.com/indexdata-docs/api/reservoir/sru.html)
 * [OAI-PMH](https://s3.amazonaws.com/indexdata-docs/api/reservoir/oai.html)
