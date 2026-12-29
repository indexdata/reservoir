package com.indexdata.reservoir.server;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

import com.indexdata.reservoir.server.metrics.IngestMetricsMicrometer;
import com.indexdata.reservoir.util.SourceId;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.FileSystem;
import io.vertx.core.http.HttpResponseExpectation;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.multipart.MultipartForm;
import org.folio.okapi.common.XOkapiHeaders;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(VertxUnitRunner.class)
public class UploadTest extends TestBase {

  Buffer marc3marcBuffer;

  Buffer marc3xmlBuffer;

  Buffer marc1xmlBuffer;

  Buffer marc3NoIdXmlBuffer;

  private static final String PERM_PREFIX = "reservoir-upload.source";

  @Before
  public void before(TestContext context) {
    FileSystem fileSystem = vertx.fileSystem();
    fileSystem
        .readFile("src/test/resources/marc3.marc")
        .onSuccess(x -> marc3marcBuffer = x)
        .compose(x -> fileSystem.readFile("src/test/resources/marc3.xml"))
        .onSuccess(x -> marc3xmlBuffer = x)
        .compose(x -> fileSystem.readFile("src/test/resources/marc1-delete.xml"))
        .onSuccess(x -> marc1xmlBuffer = x)
        .compose(x -> fileSystem.readFile("src/test/resources/marc3-no-id.xml"))
        .onSuccess(x -> marc3NoIdXmlBuffer = x)
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadOctetStream(TestContext context) {
    MultipartForm body = MultipartForm.create()
        .binaryFileUpload("records", "tiny.mrc", Buffer.buffer("01234"), "application/octet-stream");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "path")
        .sendMultipartForm(body)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("Premature end of file encountered"));
        }));
  }

  @Test
  public void uploadNonFormOctetStream(TestContext context) {
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader("Content-Type", "application/octet-stream")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "path")
        .sendBuffer(Buffer.buffer("1234"))
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("Premature end of file encountered"));
        }));
  }

  @Test
  public void uploadNonFormIso2709WithIngest(TestContext context) {
    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, "badtenant")
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendBuffer(marc3marcBuffer)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), containsString("does not exist (42P01)"));
        }));
  }

  @Test
  public void uploadNonFormNoContentType(TestContext context) {
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "path")
        .sendBuffer(Buffer.buffer("1234"))
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("Premature end of file encountered"));
        }));
  }

  @Test
  public void uploadIso2709WithIngest(TestContext context) {
    SourceId sourceId = new SourceId("SOURCE-1");
    Counter ignoredCounter = IngestMetricsMicrometer.createCounter(sourceId, "ignored");
    Counter insertedCounter = IngestMetricsMicrometer.createCounter(sourceId, "inserted");
    Counter deletedCounter = IngestMetricsMicrometer.createCounter(sourceId, "deleted");
    Counter updatedCounter = IngestMetricsMicrometer.createCounter(sourceId, "updated");
    Timer matcherTimer = IngestMetricsMicrometer.createTimer(sourceId, "matcher");
    Timer storingTimer = IngestMetricsMicrometer.createTimer(sourceId, "storing");
    Timer parsingTimer = IngestMetricsMicrometer.createTimer(sourceId, "parsing");

    double ignoredBefore = ignoredCounter.count();
    double insertedBefore = insertedCounter.count();
    double deletedBefore = deletedCounter.count();
    double updatedBefore = updatedCounter.count();
    long matcherBefore = matcherTimer.count();
    long storingBefore = storingTimer.count();
    long parsingBefore = parsingTimer.count();

    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc")
        .binaryFileUpload("records", "marc1-delete.xml", marc1xmlBuffer,  "text/xml");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("xmlFixing", "true")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("processed"), is(3));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("ignored"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("inserted"), is(3));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("updated"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("deleted"), is(0));
          assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("processed"), is(1));
          assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("ignored"), is(0));
          assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("inserted"), is(0));
          assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("updated"), is(0));
          assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("deleted"), is(1));
          return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-1")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(2));
          assertThat(insertedCounter.count(), is(insertedBefore + 3.0));
          assertThat(deletedCounter.count(), is(deletedBefore + 1.0));
          assertThat(ignoredCounter.count(), is(ignoredBefore));
          assertThat(updatedCounter.count(), is(updatedBefore));
          assertThat(matcherTimer.count(), is(matcherBefore));
          assertThat(storingTimer.count(), is(storingBefore + 4L));
          assertThat(parsingTimer.count(), is(parsingBefore + 4L));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadFilesIngestedInOrder(TestContext context) {
    // files in one request must be ingested in order: insert, delete, insert, delete, ...
    MultipartForm requestForm = MultipartForm.create();
    int rounds = 5;
    for (int i = 0; i < rounds; i++) {
      requestForm
          .binaryFileUpload("records", "marc3-" + i + ".mrc", marc3marcBuffer, "application/marc")
          .binaryFileUpload("records", "marc1-delete-" + i + ".xml", marc1xmlBuffer, "text/xml");
    }

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-6" + "\"]")
        .addQueryParam("xmlFixing", "true")
        .addQueryParam("sourceId", "SOURCE-6")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonObject("marc3-0.mrc").getInteger("inserted"), is(3));
          for (int i = 1; i < rounds; i++) {
            assertThat(responseBody.getJsonObject("marc3-" + i + ".mrc").getInteger("inserted"),
                is(1));
            assertThat(responseBody.getJsonObject("marc3-" + i + ".mrc").getInteger("updated"),
                is(2));
          }
          return webClient.getAbs(OKAPI_URL + "/reservoir/records")
              .addQueryParam("query", "sourceId = SOURCE-6")
              .putHeader(XOkapiHeaders.TENANT, TENANT_1)
              .send()
              .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          assertThat(res.bodyAsJsonObject().getJsonArray("items").size(), is(2));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadFailureRespondsAfterAllFiles(TestContext context) {
    // First file is rejected; the error must not be returned until the later files are
    // ingested. The rejected part is large, so the request only completes if it is drained.
    SourceId sourceId = new SourceId("SOURCE-7");
    Counter insertedCounter = IngestMetricsMicrometer.createCounter(sourceId, "inserted");
    Counter deletedCounter = IngestMetricsMicrometer.createCounter(sourceId, "deleted");
    double insertedBefore = insertedCounter.count();
    double deletedBefore = deletedCounter.count();

    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "bad.txt", Buffer.buffer(new byte[8 * 1024 * 1024]),
            "text/plain");
    int rounds = 5;
    for (int i = 0; i < rounds; i++) {
      requestForm
          .binaryFileUpload("records", "marc3-" + i + ".mrc", marc3marcBuffer, "application/marc")
          .binaryFileUpload("records", "marc1-delete-" + i + ".xml", marc1xmlBuffer, "text/xml");
    }

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-7" + "\"]")
        .addQueryParam("xmlFixing", "true")
        .addQueryParam("sourceId", "SOURCE-7")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .map(res -> {
          assertThat(res.bodyAsString(), is("Unsupported content-type: text/plain"));
          // every round must be done when the response is sent: 3 inserts in the first
          // round, then 1 per round (the other 2 records are updates), 1 delete per round
          assertThat(insertedCounter.count(), is(insertedBefore + 3.0 + (rounds - 1)));
          assertThat(deletedCounter.count(), is(deletedBefore + rounds));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadParseFailureDrainsRemainder(TestContext context) {
    // A supported file fails parsing at its start, with most of it still unread, after the
    // parser and pipe have installed their handlers. The remainder must be drained, so the
    // request completes, and the next file must still be ingested. Here the parser
    // (MappingReadStream) drains its input itself after the error; the drain in
    // UploadService is for files that fail before a parser is attached, which
    // uploadFailureRespondsAfterAllFiles covers.
    SourceId sourceId = new SourceId("SOURCE-9");
    Counter insertedCounter = IngestMetricsMicrometer.createCounter(sourceId, "inserted");
    double insertedBefore = insertedCounter.count();

    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "bad.mrc", Buffer.buffer(new byte[8 * 1024 * 1024]),
            "application/marc")
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer, "application/marc");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-9" + "\"]")
        .addQueryParam("sourceId", "SOURCE-9")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .map(res -> {
          assertThat(insertedCounter.count(), is(insertedBefore + 3.0));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadIngestFailureWaitsForPendingWrites(TestContext context) {
    // First file is MARCXML truncated at the end, so it fails during ingest after some of
    // its records were written. The next file deletes the last of those records; it must
    // still be ingested, after the failing file, and the error must be reported.
    // Note: with files this small the failing file's inserts are done before the delete
    // gets to the database, so this does not catch a missing wait for pending writes.
    String truncated = marc3xmlBuffer.toString().replace("</collection>", "<record>");
    // delete the last record written before the parse error instead of the first
    String delete = marc1xmlBuffer.toString().replace("   73209622 //r823", "   11224466 ");
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3-truncated.xml", Buffer.buffer(truncated), "text/xml")
        .binaryFileUpload("records", "marc1-delete.xml", Buffer.buffer(delete), "text/xml");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-8" + "\"]")
        .addQueryParam("xmlFixing", "true")
        .addQueryParam("sourceId", "SOURCE-8")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .compose(res -> webClient.getAbs(OKAPI_URL + "/reservoir/records")
            .addQueryParam("query", "sourceId = SOURCE-8")
            .putHeader(XOkapiHeaders.TENANT, TENANT_1)
            .send()
            .expecting(HttpResponseExpectation.SC_OK))
        .map(res -> {
          JsonArray items = res.bodyAsJsonObject().getJsonArray("items");
          assertThat(items.size(), greaterThan(0));
          for (int i = 0; i < items.size(); i++) {
            assertThat(items.getJsonObject(i).getString("localId"), not(startsWith("11224466")));
          }
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadIso2709WithBadTenant(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc")
        .binaryFileUpload("records", "marc1-delete.xml", marc1xmlBuffer,  "text/xml");

    // go straight to module without Okapi intercepting
    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .putHeader(XOkapiHeaders.TENANT, "badtenant")
        .addQueryParam("xmlFixing", "true")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), containsString("does not exist (42P01)"));
        }));
  }

  @Test
  public void uploadIso2709WithoutIngest(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("ingest", "false")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_OK)
        .onComplete(context.asyncAssertSuccess(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("processed"), is(3));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("ignored"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("inserted"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("updated"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("deleted"), is(0));
        }));
  }

  @Test
  public void uploadNonFormIso2709WithoutIngest(TestContext context) {
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .putHeader("Content-Type", "application/octet-stream")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("ingest", "false")
        .addQueryParam("fileName", "marc3.mrc")
        .sendBuffer(marc3marcBuffer)
        .expecting(HttpResponseExpectation.SC_OK)
        .onComplete(context.asyncAssertSuccess(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("processed"), is(3));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("ignored"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("inserted"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("updated"), is(0));
          assertThat(responseBody.getJsonObject("marc3.mrc").getInteger("deleted"), is(0));
        }));
  }

  @Test
  public void uploadMarcXmlDelete(TestContext context) {
    MultipartForm requestForm1 = MultipartForm.create()
        .binaryFileUpload("records", "marc3.xml", marc3xmlBuffer,  "text/xml");
    MultipartForm requestForm2 = MultipartForm.create()
        .binaryFileUpload("records", "marc1-delete.xml", marc1xmlBuffer,  "text/xml");

    // upload 3 new records
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-2" + "\"]")
        .addQueryParam("xmlFixing", "false")
        .addQueryParam("sourceId", "SOURCE-2")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath",  "$.marc.fields[*].001")
        .sendMultipartForm(requestForm1)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("processed"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("ignored"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("inserted"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("updated"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("deleted"), is(0));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-2")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(3));
          return null;
        })
        .compose(c1 ->
            // upload 1 "delete" record
            webClient.postAbs(OKAPI_URL + "/reservoir/upload")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-2" + "\"]")
                .addQueryParam("xmlFixing", "true")
                .addQueryParam("sourceId", "SOURCE-2")
                .addQueryParam("sourceVersion", "1")
                .addQueryParam("localIdPath",  "$.marc.fields[*].001")
                .sendMultipartForm(requestForm2)
                .expecting(HttpResponseExpectation.SC_OK))
                .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("processed"), is(1));
            assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("ignored"), is(0));
            assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("inserted"), is(0));
            assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("updated"), is(0));
            assertThat(responseBody.getJsonObject("marc1-delete.xml").getInteger("deleted"), is(1));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-2")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(2));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadMarcXmlTwice(TestContext context) {
    MultipartForm requestForm1 = MultipartForm.create()
        .binaryFileUpload("records", "marc3.xml", marc3xmlBuffer,  "text/xml");

    // upload 3 new records
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-5" + "\"]")
        .addQueryParam("xmlFixing", "false")
        .addQueryParam("sourceId", "SOURCE-5")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath",  "$.marc.fields[*].001")
        .sendMultipartForm(requestForm1)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("processed"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("ignored"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("inserted"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("updated"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("deleted"), is(0));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-5")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
              })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(3));
          return null;
        })
        .compose(c1 ->
            // upload 1 "delete" record
            webClient.postAbs(OKAPI_URL + "/reservoir/upload")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-5" + "\"]")
                .addQueryParam("xmlFixing", "true")
                .addQueryParam("sourceId", "SOURCE-5")
                .addQueryParam("sourceVersion", "1")
                .addQueryParam("localIdPath",  "$.marc.fields[*].001")
                .sendMultipartForm(requestForm1)
                .expecting(HttpResponseExpectation.SC_OK))
        .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("processed"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("ignored"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("inserted"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("updated"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("deleted"), is(0));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-5")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(3));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadMarcXmlNoId(TestContext context) {
    MultipartForm requestForm1 = MultipartForm.create()
        .binaryFileUpload("records", "marc3-no-id.xml", marc3NoIdXmlBuffer,  "text/xml");

    // upload 3 new records, but one without 001
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-3" + "\"]")
        .addQueryParam("sourceId", "SOURCE-3")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm1)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc3-no-id.xml").getInteger("processed"), is(3));
            assertThat(responseBody.getJsonObject("marc3-no-id.xml").getInteger("ignored"), is(1));
            assertThat(responseBody.getJsonObject("marc3-no-id.xml").getInteger("inserted"), is(2));
            assertThat(responseBody.getJsonObject("marc3-no-id.xml").getInteger("updated"), is(0));
            assertThat(responseBody.getJsonObject("marc3-no-id.xml").getInteger("deleted"), is(0));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-3")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(2));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadMarcXmlWithIdButPathGivesEmpty(TestContext context) {
    MultipartForm requestForm1 = MultipartForm.create()
        .binaryFileUpload("records", "marc3.xml", marc3xmlBuffer,  "text/xml");

    // upload 3 new records, but provide idPath that returns empty
    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-4" + "\"]")
        .addQueryParam("sourceId", "SOURCE-4")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "empty")
        .sendMultipartForm(requestForm1)
        .expecting(HttpResponseExpectation.SC_OK)
        .compose(res -> {
            JsonObject responseBody = res.bodyAsJsonObject();
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("processed"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("ignored"), is(3));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("inserted"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("updated"), is(0));
            assertThat(responseBody.getJsonObject("marc3.xml").getInteger("deleted"), is(0));
            return webClient.getAbs(OKAPI_URL + "/reservoir/records")
                .addQueryParam("query", "sourceId = SOURCE-4")
                .putHeader(XOkapiHeaders.TENANT, TENANT_1)
                .send()
                .expecting(HttpResponseExpectation.SC_OK);
        })
        .map(res -> {
          JsonObject responseBody = res.bodyAsJsonObject();
          assertThat(responseBody.getJsonArray("items").size(), is(0));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadMarcXmlWithIdMalformedPath(TestContext context) {
    MultipartForm requestForm1 = MultipartForm.create()
        .binaryFileUpload("records", "marc3.xml", marc3xmlBuffer,  "text/xml");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-4" + "\"]")
        .addQueryParam("sourceId", "SOURCE-4")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "empt[y")
        .sendMultipartForm(requestForm1)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .map(res -> {
          String responseBody = res.bodyAsString();
          assertThat(responseBody, startsWith("malformed 'localIdPath'"));
          return null;
        })
        .onComplete(context.asyncAssertSuccess());
  }

  @Test
  public void uploadPdf(TestContext context) {
    WebClient webClient = WebClient.create(vertx);

    MultipartForm body = MultipartForm.create()
        .binaryFileUpload("records", "records.mrc", Buffer.buffer("0"),  "application/pdf");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "path")
        .sendMultipartForm(body)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res ->
            assertThat(res.bodyAsString(), containsString("Unsupported content-type: application/pdf"))
        ));
  }

  @Test
  public void uploadRaw(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .addQueryParam("localIdPath", "path")
        .addQueryParam("raw", "true")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_OK)
        .onComplete(context.asyncAssertSuccess(res ->
            assertThat(res.bodyAsString(), is("{}"))
        ));
  }

  @Test
  public void uploadMissingSourceId(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(OKAPI_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.TENANT, TENANT_1)
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("sourceId is a required parameter"));
        }));
  }

  @Test
  public void uploadMissingTenantAllSourcesPerm(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"reservoir-upload.all-sources\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("X-Okapi-Tenant header is missing"));
        }));
  }


  @Test
  public void uploadMissingTenant(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.PERMISSIONS, "[\"" + PERM_PREFIX + "." + "SOURCE-1" + "\"]")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_BAD_REQUEST)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("X-Okapi-Tenant header is missing"));
        }));
  }

  @Test
  public void uploadMissingPermission(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_FORBIDDEN)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("Insufficient permissions to upload records for source 'SOURCE-1'"));
        }));
  }

  @Test
  public void uploadMalformedPermission(TestContext context) {
    MultipartForm requestForm = MultipartForm.create()
        .binaryFileUpload("records", "marc3.mrc", marc3marcBuffer,  "application/marc");

    webClient.postAbs(MODULE_URL + "/reservoir/upload")
        .putHeader(XOkapiHeaders.PERMISSIONS, "reservoir-upload.all-sources")
        .addQueryParam("sourceId", "SOURCE-1")
        .addQueryParam("sourceVersion", "1")
        .sendMultipartForm(requestForm)
        .expecting(HttpResponseExpectation.SC_FORBIDDEN)
        .onComplete(context.asyncAssertSuccess(res -> {
          assertThat(res.bodyAsString(), is("Cannot verify permissions to upload records for source 'SOURCE-1'"));
        }));
  }

}
