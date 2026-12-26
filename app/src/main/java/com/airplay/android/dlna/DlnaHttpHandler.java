package com.airplay.android.dlna;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

/** HTTP descriptions and SOAP actions. No GENA subscription is advertised. */
final class DlnaHttpHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final String XML_TYPE = "text/xml; charset=\"utf-8\"";
    private final byte[] description;
    private final DlnaController controller;

    DlnaHttpHandler(String friendlyName, String uuid, String urlBase, DlnaController controller) {
        this(DlnaXmls.deviceDescription(friendlyName, uuid, urlBase)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8), controller);
    }

    DlnaHttpHandler(byte[] description, DlnaController controller) {
        this.description = description;
        this.controller = controller;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        String path = request.uri();
        String method = request.method().name();

        FullHttpResponse response;
        byte[] xml = DlnaXmls.document(path, description);
        if (xml != null && method.equals("GET")) {
            response = xmlResponse(HttpResponseStatus.OK, xml);
        } else if (path.startsWith("/event/")) {
            response = textResponse(HttpResponseStatus.PRECONDITION_FAILED, "Polling only");
        } else if ("POST".equals(method) && path.startsWith("/control/")) {
            response = handleSoap(request, ctx);
        } else {
            response = textResponse(HttpResponseStatus.NOT_FOUND, "not found");
        }

        HttpUtil.setContentLength(response, response.content().readableBytes());
        ctx.writeAndFlush(response).addListener(io.netty.channel.ChannelFutureListener.CLOSE);
    }

    private FullHttpResponse handleSoap(FullHttpRequest request, ChannelHandlerContext ctx) {
        String service = request.uri().substring("/control/".length());
        SoapCall call;
        try {
            call = SoapCall.parse(service, request.content().toString(java.nio.charset.StandardCharsets.UTF_8),
                    request.headers().get("SOAPACTION", ""));
        } catch (Exception malformed) {
            return soapFault(new SoapFault(402, "Invalid Args", "SOAP"));
        }
        try {
            if (!service.equals("ConnectionManager") && !"0".equals(call.get("InstanceID")))
                throw new SoapFault(service.equals("RenderingControl") ? 702 : 718, "Invalid InstanceID", "");
            if (service.equals("RenderingControl") && !"Master".equals(call.get("Channel")))
                throw new SoapFault(402, "Invalid Args", "Channel");
            if (call.action.equals("Play") && !"1".equals(call.get("Speed")))
                throw new SoapFault(717, "Play speed not supported", "");
            if (call.action.equals("GetCurrentConnectionInfo") && !"0".equals(call.get("ConnectionID")))
                throw new SoapFault(706, "Invalid connection reference", "");
            java.net.SocketAddress remote = ctx.channel().remoteAddress();
            if (remote instanceof java.net.InetSocketAddress && !controller.approved(
                    ((java.net.InetSocketAddress) remote).getAddress().getHostAddress()))
                throw new SoapFault(606, "Action not authorized", "");
            return xmlResponse(handleAction(service, call.action, call));
        } catch (SoapFault e) { return soapFault(e); }
    }

    private String handleAction(String service, String action, SoapCall body) throws SoapFault {
        switch (service) {
            case "AVTransport":
                return avTransport(action, body);
            case "RenderingControl":
                return renderingControl(action, body);
            case "ConnectionManager":
                return connectionManager(action);
            default:
                throw new SoapFault(404, "Invalid Action", "Unknown service " + service);
        }
    }

    private String avTransport(String action, SoapCall body) throws SoapFault {
        DlnaController.Snapshot state = controller.snapshot();
        switch (action) {
            case "SetAVTransportURI":
                String uri = body.get("CurrentURI");
                if (!MediaSource.allowed(uri)) {
                    throw new SoapFault(716, "Resource not found", "empty CurrentURI");
                }
                if (!controller.onSetUri(uri, body.get("CurrentURIMetaData"))) {
                    throw new SoapFault(701, "Transition not available", "Receiver busy");
                }
                return response(action, "AVTransport", "");
            case "Play":
                if (!controller.onPlay()) {
                    throw new SoapFault(701, "Transition not available", "Receiver busy");
                }
                return response(action, "AVTransport", "");
            case "Pause":
                if (!controller.onPause()) throw new SoapFault(701, "Transition not available", "");
                return response(action, "AVTransport", "");
            case "Stop":
                controller.onStopPlayback();
                return response(action, "AVTransport", "");
            case "Seek": {
                String unit = body.get("Unit");
                String target = body.get("Target");
                if (!"REL_TIME".equals(unit) && !"ABS_TIME".equals(unit)) {
                    throw new SoapFault(710, "Transition not available",
                            "only time seeks are supported");
                }
                long ms = DlnaController.parseClock(target);
                if (ms < 0) {
                    throw new SoapFault(402, "Invalid Args", "Target");
                }
                controller.onSeek(ms);
                return response(action, "AVTransport", "");
            }
            case "GetPositionInfo":
                return response(action, "AVTransport",
                        out("Track", state.uri.isEmpty() ? "0" : "1")
                                + out("TrackDuration",
                                DlnaController.formatClock(state.duration))
                                + out("TrackMetaData", "")
                                + out("TrackURI", DlnaXmls.xmlEscape(state.uri))
                                + out("RelTime", DlnaController.formatClock(state.position))
                                + out("AbsTime", DlnaController.formatClock(state.position))
                                + out("RelCount", "2147483647") + out("AbsCount", "2147483647"));
            case "GetTransportInfo":
                return response(action, "AVTransport",
                        out("CurrentTransportState", state.transport)
                                + out("CurrentTransportStatus", state.error ? "ERROR_OCCURRED" : "OK")
                                + out("CurrentSpeed", "1"));
            case "GetMediaInfo":
                return response(action, "AVTransport",
                        out("NrTracks", state.uri.isEmpty() ? "0" : "1")
                                + out("MediaDuration",
                                DlnaController.formatClock(state.duration))
                                + out("CurrentURI", DlnaXmls.xmlEscape(state.uri))
                                + out("URIMetaData", "")
                                + out("NextURI", "")
                                + out("NextURIMetaData", "")
                                + out("PlayMedium", "NETWORK")
                                + out("RecordMedium", "NOT_IMPLEMENTED")
                                + out("WriteStatus", "NOT_WRITABLE"));
            case "GetTransportSettings":
                return response(action, "AVTransport",
                        out("PlayMode", "NORMAL") + out("RecQualityMode", "NOT_IMPLEMENTED"));
            case "GetDeviceCapabilities":
                return response(action, "AVTransport",
                        out("PlayMedia", "NETWORK")
                                + out("RecMedia", "NOT_IMPLEMENTED")
                                + out("RecFormats", "NOT_IMPLEMENTED"));
            default:
                throw new SoapFault(401, "Invalid Action", action + " not supported");
        }
    }

    private String renderingControl(String action, SoapCall body) throws SoapFault {
        switch (action) {
            case "GetVolume":
                return response(action, "RenderingControl",
                        out("CurrentVolume", String.valueOf(controller.volume())));
            case "SetVolume":
                try {
                    int volume = Integer.parseInt(body.get("DesiredVolume"));
                    if (volume < 0 || volume > 100) throw new NumberFormatException();
                    controller.onVolume(volume);
                } catch (NumberFormatException e) {
                    throw new SoapFault(402, "Invalid Args", "DesiredVolume");
                }
                return response(action, "RenderingControl", "");
            case "GetMute":
                return response(action, "RenderingControl", out("CurrentMute", controller.muted() ? "1" : "0"));
            case "SetMute":
                String mute = body.get("DesiredMute");
                if ("1".equals(mute) || "true".equals(mute)) controller.mute(true);
                else if ("0".equals(mute) || "false".equals(mute)) controller.mute(false);
                else throw new SoapFault(402, "Invalid Args", "DesiredMute");
                return response(action, "RenderingControl", "");
            default:
                throw new SoapFault(401, "Invalid Action", action + " not supported");
        }
    }

    private String connectionManager(String action) throws SoapFault {
        switch (action) {
            case "GetProtocolInfo":
                return response(action, "ConnectionManager",
                        out("Source", "")
                                + out("Sink", "http-get:*:video/*:*,http-get:*:audio/*:*"));
            case "GetCurrentConnectionIDs":
                return response(action, "ConnectionManager", out("ConnectionIDs", "0"));
            case "GetCurrentConnectionInfo":
                return response(action, "ConnectionManager",
                        out("RcsID", "0")
                                + out("AVTransportID", "0")
                                + out("ProtocolInfo", "")
                                + out("PeerConnectionManager", "")
                                + out("PeerConnectionID", "-1")
                                + out("Direction", "Input")
                                + out("Status", "OK"));
            default:
                throw new SoapFault(401, "Invalid Action", action + " not supported");
        }
    }

    // ---- SOAP document helpers ----------------------------------------------------------

    private static String out(String name, String value) {
        return "<" + name + ">" + (value == null ? "" : value) + "</" + name + ">";
    }

    private static String response(String action, String service, String outArgs) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n"
                + "<s:Body>\n"
                + "<u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:" + service
                + ":1\">\n" + outArgs + "\n</u:" + action + "Response>\n"
                + "</s:Body>\n</s:Envelope>\n";
    }

    private static FullHttpResponse soapFault(SoapFault fault) {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n"
                + "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>\n"
                + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">"
                + "<errorCode>" + fault.code + "</errorCode>"
                + "<errorDescription>" + DlnaXmls.xmlEscape(fault.description) + "</errorDescription>"
                + "</UPnPError></detail></s:Fault></s:Body>\n</s:Envelope>\n";
        return xmlResponse(HttpResponseStatus.INTERNAL_SERVER_ERROR, xml);
    }

    private static FullHttpResponse xmlResponse(String xml) {
        return xmlResponse(HttpResponseStatus.OK, xml);
    }

    private static FullHttpResponse xmlResponse(HttpResponseStatus status, String xml) {
        return xmlResponse(status, xml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static FullHttpResponse xmlResponse(HttpResponseStatus status, byte[] xml) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.wrappedBuffer(xml).asReadOnly());
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, XML_TYPE);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        return response;
    }

    private static FullHttpResponse textResponse(HttpResponseStatus status, String text) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.wrappedBuffer(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        return response;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.close();
    }

    /** Minimal UPnP fault for control endpoints. */
    private static final class SoapFault extends Exception {
        final int code;
        final String description;

        SoapFault(int code, String description, String detail) {
            super(description + (detail == null ? "" : ": " + detail));
            this.code = code;
            this.description = description;
        }
    }
}
