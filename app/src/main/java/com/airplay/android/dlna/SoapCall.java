package com.airplay.android.dlna;

import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Accept either an envelope or one bare UPnP action. Arguments are text only. */
final class SoapCall extends DefaultHandler {
    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private final String service;
    private final StringBuilder text = new StringBuilder();
    private final Map<String,String> values = new HashMap<>();
    private int depth, bodyDepth = -1, actionDepth;
    private boolean envelope;
    String action;

    private SoapCall(String name) { service = "urn:schemas-upnp-org:service:" + name + ":1"; }

    static SoapCall parse(String name, String body, String header) throws Exception {
        if (body.length() > 262144 || body.contains("<!DOCTYPE") || body.contains("<!ENTITY"))
            throw new SAXException("Unsupported XML");
        SoapCall call = new SoapCall(name);
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.newSAXParser().parse(new InputSource(new StringReader(body)), call);
        String expected = header.replace("\"", "").trim();
        if (call.action == null || (!expected.isEmpty() && !expected.equals(call.action)
                && !expected.equals(call.service + "#" + call.action))) throw new SAXException("Invalid action");
        return call;
    }

    @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
        throw new SAXException("External entities disabled");
    }

    @Override public void startElement(String uri, String name, String q, Attributes attrs) throws SAXException {
        if (++depth > 6) throw new SAXException("Too deep");
        if (depth == 1) {
            envelope = SOAP.equals(uri) && "Envelope".equals(name);
            if (envelope) return;
            bodyDepth = 0;
        }
        if (envelope && depth == 2 && SOAP.equals(uri) && "Body".equals(name)) {
            if (bodyDepth != -1) throw new SAXException("Duplicate Body");
            bodyDepth = depth;
            return;
        }
        if (bodyDepth < 0) return;
        if (depth == bodyDepth + 1) {
            if (action != null || (!uri.isEmpty() && !service.equals(uri))) throw new SAXException("Wrong service");
            action = name;
            actionDepth = depth;
        } else if (depth == actionDepth + 1 && action != null) {
            if (values.size() >= 32 || values.containsKey(name)) throw new SAXException("Invalid arguments");
            text.setLength(0);
        } else throw new SAXException("Unexpected nested element");
    }

    @Override public void characters(char[] chars, int start, int count) {
        if (action != null && depth == actionDepth + 1) text.append(chars, start, count);
    }

    @Override public void endElement(String uri, String name, String q) {
        if (action != null && depth == actionDepth + 1) values.put(name, text.toString().trim());
        if (depth == bodyDepth) bodyDepth = -2;
        depth--;
    }

    String get(String name) { return values.get(name); }
}
