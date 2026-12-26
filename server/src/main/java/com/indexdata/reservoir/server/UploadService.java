package com.indexdata.reservoir.server;

import com.indexdata.reservoir.server.metrics.IngestMetrics;
import com.indexdata.reservoir.util.readstream.MappingReadStream;
import com.indexdata.reservoir.util.readstream.MarcJsonToIngestMapper;
import com.indexdata.reservoir.util.readstream.MarcToJsonParser;
import com.indexdata.reservoir.util.readstream.MarcXmlParserToJson;
import com.indexdata.reservoir.util.readstream.XmlFixer;
import com.indexdata.reservoir.util.readstream.XmlParser;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import io.vertx.core.streams.ReadStream;
import io.vertx.ext.web.RoutingContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.okapi.common.HttpResponse;

public class UploadService {

  private static final Logger log = LogManager.getLogger(UploadService.class);

  private Future<IngestStats> uploadPayloadStream(ReadStream<JsonObject> upload,
      IngestWriteStream ingestWriteStream) {

    return upload.pipeTo(ingestWriteStream).map(x -> ingestWriteStream.stats());
  }

  /**
   * non-OpenAPI upload records service handler.
   *
   * <p>Does not produce HTTP response in case of failures.
   * @param ctx routing context
   * @return async result
   */
  public Future<Void> uploadRecords(RoutingContext ctx) {
    try {
      String sourceId = IngestParams.validateSourceId(ctx.request());
      Tenant.ensurePermissionsSource(ctx, sourceId);
      IngestParams params = new IngestParams(ctx.request());
      HttpServerRequest request = ctx.request();
      Future<IngestStatsByFile> future;
      if (params.contentType != null && params.contentType.startsWith("multipart/form-data")) {
        request.setExpectMultipart(true);
        List<Future<IngestStats>> futures = new ArrayList<>();
        IngestStatsByFile statsByFile = new IngestStatsByFile();
        // Ingest files one at a time, in the order they were sent, so that a later file
        // (e.g. with deletes) sees the effect of an earlier one. Each upload is paused
        // (buffered, with back-pressure on the request) until the previous one is done.
        request.uploadHandler(upload -> {
          upload.pause();
          Future<IngestStats> previous = futures.isEmpty()
              ? Future.succeededFuture() : futures.getLast();
          futures.add(previous
              .transform(x ->
                  uploadContent(ctx, upload, params, upload.filename(), upload.contentType()))
              .onSuccess(statsByFile::addStats)
              // drain whatever is left of a failed upload, so the request can complete
              .onFailure(e -> upload.handler(null).endHandler(null).resume()));
        });
        Promise<IngestStatsByFile> promise = Promise.promise();
        // join, not all: respond only when every queued file is done, also after a failure,
        // so no records change after the client has its response
        request.endHandler(e1 ->
            Future.join(futures).map(res -> statsByFile).onComplete(promise));
        future = promise.future();
      } else {
        future = uploadContent(ctx, request, params, params.fileName, params.contentType)
            .<IngestStatsByFile>map(IngestStatsByFile::new);
      }
      return future.compose(res -> HttpResponse.responseJson(ctx, 200).end(res.toJson().encode()));
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
  }

  private Future<IngestStats> uploadContent(RoutingContext ctx, ReadStream<Buffer> readStream,
      IngestParams params, String fileName, String contentType) {
    try {
      if (params.raw) {
        Promise<IngestStats> promise = Promise.promise();
        AtomicLong sz = new AtomicLong();
        readStream.handler(x -> sz.addAndGet(x.length()));
        readStream.endHandler(end -> {
          log.info("Total size {}", sz.get());
          promise.complete();
        });
        readStream.resume();
        return promise.future(); // a null pointer is returned
      }
      Storage storage = new Storage(ctx.vertx(), Tenant.get(ctx), ctx.request().method());
      int queueSize = storage.db().pool().getPoolOptions().getMaxSize() * 10;
      log.info("{} uploading. {} queueSize: {} tenant: {}",
          params.getSummary(fileName), params.getDetails(contentType),
          queueSize, storage.getTenant());
      var ingestWriteStream = new IngestWriteStream(
          ctx.vertx(), storage, params, fileName, contentType);
      ingestWriteStream.setWriteQueueMaxSize(queueSize);
      return uploadContent(readStream, ingestWriteStream, contentType, params.xmlFixing,
          params.ingestMetrics);
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
  }

  private Future<IngestStats> uploadContent(ReadStream<Buffer> request,
      IngestWriteStream ingestWriteStream, String contentType, boolean xmlFixing,
      IngestMetrics ingestMetrics) {
    ReadStream<JsonObject> parser;
    if (contentType == null) {
      contentType = "application/octet-stream";
    }

    MarcJsonToIngestMapper.TimingConsumer timingJsonMapper = ingestMetrics::recordParsing;

    switch (contentType) {
      case "application/octet-stream", "application/marc" ->
          parser = new MarcToJsonParser(request);
      case "application/xml", "text/xml" ->
          parser = new MarcXmlParserToJson(
              XmlParser.newParser(xmlFixing ? new XmlFixer(request) : request));
      default -> {
        return Future.failedFuture("Unsupported content-type: " + contentType);
      }
    }
    parser = new MappingReadStream<>(parser, new MarcJsonToIngestMapper(timingJsonMapper));
    return uploadPayloadStream(parser, ingestWriteStream);
  }
}
