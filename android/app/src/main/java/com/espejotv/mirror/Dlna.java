package com.espejotv.mirror;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Pide a un televisor DLNA que reproduzca una URL. Es el camino de las apps de «duplicar pantalla». */
public final class Dlna {
    private Dlna() {}

    public static void play(String controlUrl, String mediaUrl) throws IOException {
        String didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>Espejo TV</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:video/mpeg:*\">" + mediaUrl + "</res>"
                + "</item></DIDL-Lite>";
        String set = envelope("SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>" + xml(mediaUrl) + "</CurrentURI>"
                        + "<CurrentURIMetaData>" + xml(didl) + "</CurrentURIMetaData>");
        post(controlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", set);
        String play = envelope("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
        post(controlUrl, "urn:schemas-upnp-org:service:AVTransport:1#Play", play);
    }

    private static String xml(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '&') out.append(new char[] {'&', 'a', 'm', 'p', ';'});
            else if (c == '<') out.append(new char[] {'&', 'l', 't', ';'});
            else if (c == '>') out.append(new char[] {'&', 'g', 't', ';'});
            else if (c == '"') out.append(new char[] {'&', 'q', 'u', 'o', 't', ';'});
            else out.append(c);
        }
        return out.toString();
    }

    private static String envelope(String action, String inner) {
        return "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + inner
                + "</u:" + action + "></s:Body></s:Envelope>";
    }

    private static void post(String controlUrl, String soapAction, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) new URL(controlUrl).openConnection();
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        connection.setRequestProperty("SOAPAction", "\"" + soapAction + "\"");
        connection.setRequestProperty("Content-Length", String.valueOf(bytes.length));
        connection.setRequestProperty("Connection", "close");
        OutputStream out = connection.getOutputStream();
        out.write(bytes);
        out.flush();
        out.close();
        int code = connection.getResponseCode();
        InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (stream != null) {
            byte[] junk = new byte[256];
            while (stream.read(junk) >= 0) {
                // consume
            }
            stream.close();
        }
        connection.disconnect();
        if (code >= 400) throw new IOException("el televisor rechazó la reproducción (" + code + ")");
    }
}
