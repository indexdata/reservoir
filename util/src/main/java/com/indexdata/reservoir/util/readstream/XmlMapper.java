package com.indexdata.reservoir.util.readstream;

import com.fasterxml.aalto.AsyncByteArrayFeeder;
import com.fasterxml.aalto.AsyncXMLInputFactory;
import com.fasterxml.aalto.AsyncXMLStreamReader;
import com.fasterxml.aalto.stax.InputFactoryImpl;
import io.vertx.core.buffer.Buffer;
import java.util.Arrays;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Stream mapper based on <a href="https://github.com/FasterXML/aalto-xml">Aalto XML</a>.
 *
 * <p>A leading UTF-8 byte order mark is skipped, because Aalto's async parser rejects it.
 */
public class XmlMapper
    implements Mapper<Buffer, XMLStreamReader> {
  private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  private final AsyncXMLStreamReader<AsyncByteArrayFeeder> parser;

  // number of BOM bytes seen at start of input; -1 when past the start
  private int bomMatched = 0;

  private boolean ended;

  XmlMapper() {
    AsyncXMLInputFactory factory = new InputFactoryImpl();
    parser = factory.createAsyncForByteArray();
  }

  @Override
  public XMLStreamReader poll() {
    try {
      if (parser.hasNext() && parser.next() != AsyncXMLStreamReader.EVENT_INCOMPLETE) {
        return parser;
      }
      // even though we have told the parse of endOfInput, it still does not throw an
      // error when on incomplete input, so we have to make that check ourselves.
      if (ended && parser.getEventType() == AsyncXMLStreamReader.EVENT_INCOMPLETE) {
        throw new XMLStreamException("Incomplete input", parser.getLocation());
      }
      return null;
    } catch (XMLStreamException e) {
      throw new XmlMapperException(e);
    }
  }

  @Override
  public void end() {
    ended = true;
    if (bomMatched > 0) {
      // input ended with an incomplete BOM; let the parser report it
      feed(Arrays.copyOf(BOM, bomMatched));
      bomMatched = -1;
    }
    parser.getInputFeeder().endOfInput();
  }

  @Override
  public void push(Buffer buffer) {
    byte[] bytes = buffer.getBytes();
    feed(bomMatched < 0 ? bytes : skipBom(bytes));
  }

  private byte[] skipBom(byte[] bytes) {
    int offset = 0;
    while (offset < bytes.length && bytes[offset] == BOM[bomMatched]) {
      offset++;
      bomMatched++;
      if (bomMatched == BOM.length) {
        bomMatched = -1;
        return Arrays.copyOfRange(bytes, offset, bytes.length);
      }
    }
    if (offset == bytes.length) {
      return new byte[0]; // could still be a BOM, need more input
    }
    // not a BOM; pass on everything, including what was held back earlier
    byte[] result = Buffer.buffer()
        .appendBytes(BOM, 0, bomMatched)
        .appendBytes(bytes, offset, bytes.length - offset)
        .getBytes();
    bomMatched = -1;
    return result;
  }

  private void feed(byte[] bytes) {
    try {
      // always start at 0, as Aalto 1.4.0 computes a wrong end for other start offsets
      parser.getInputFeeder().feedInput(bytes, 0, bytes.length);
    } catch (XMLStreamException e) {
      throw new XmlMapperException(e);
    }
  }

}
