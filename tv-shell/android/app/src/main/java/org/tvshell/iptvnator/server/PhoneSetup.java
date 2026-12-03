package org.tvshell.iptvnator.server;

import android.util.Log;

import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.backend.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * "Add from phone": a short-lived LAN page the TV shows as a QR code.
 *
 * <p>The phone opens {@code http://<tv-ip>:<port>/<token>}, fills a small form (M3U link, Xtream or
 * Stalker) and posts it back. The TV's loopback API ({@code /api/phone-setup/*}) hands the result to
 * the PWA, which only <em>prefills</em> its regular add-source form: the person still reviews and
 * confirms on the TV, so a stranger on the Wi-Fi cannot add anything on their own.
 *
 * <p>Only one session at a time, a random 128-bit token in the path, ten minutes of life, one small
 * request body, and the listener is closed as soon as the TV collects the answer or the dialog closes.
 */
public final class PhoneSetup {
    private static final long TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_BODY = 8 * 1024;
    private static final int MAX_FIELD = 2048;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Object lock = new Object();
    private LanServer server;
    private String token;
    private String url;
    private long expiresAt;
    private String pending; // validated candidate JSON, waiting for the TV

    /** Opens (or reopens) a session; returns {@code {"url":"http://…","expiresIn":600}} or throws. */
    public String start() throws IOException {
        synchronized (lock) {
            stopLocked();
            String ip = lanAddress();
            if (ip == null) throw new IOException("The TV has no local network address");
            byte[] raw = new byte[16];
            RANDOM.nextBytes(raw);
            StringBuilder hex = new StringBuilder();
            for (byte b : raw) hex.append(String.format("%02x", b));
            LanServer lan = new LanServer();
            lan.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
            token = hex.toString();
            server = lan;
            expiresAt = System.currentTimeMillis() + TTL_MS;
            pending = null;
            url = "http://" + ip + ":" + lan.getListeningPort() + "/" + token;
            Map<String, Object> out = Json.object();
            out.put("url", url);
            out.put("expiresIn", (int) (TTL_MS / 1000));
            return Json.write(out);
        }
    }

    /** {@code {"status":"waiting"|"expired"|"idle"}} or {@code {"status":"submitted","candidate":{…}}}. */
    public String poll() {
        synchronized (lock) {
            Map<String, Object> out = Json.object();
            if (server == null) {
                out.put("status", "idle");
            } else if (pending != null) {
                out.put("status", "submitted");
                out.put("candidate", new Json.Raw(pending));
                stopLocked(); // one answer per session
            } else if (System.currentTimeMillis() > expiresAt) {
                out.put("status", "expired");
                stopLocked();
            } else {
                out.put("status", "waiting");
            }
            return Json.write(out);
        }
    }

    public void stop() {
        synchronized (lock) {
            stopLocked();
        }
    }

    private void stopLocked() {
        if (server != null) {
            try {
                server.stop();
            } catch (RuntimeException ignored) {
                // closing a listener must never take the app down
            }
        }
        server = null;
        token = null;
        url = null;
        pending = null;
    }

    private boolean accept(String candidateJson) {
        synchronized (lock) {
            if (server == null || System.currentTimeMillis() > expiresAt) return false;
            pending = candidateJson;
            return true;
        }
    }

    private boolean tokenMatches(String candidate) {
        synchronized (lock) {
            return token != null && candidate != null && constantTimeEquals(token, candidate);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    /** The first private IPv4 address on an interface that is up (Wi-Fi, or a USB Ethernet adapter). */
    static String lanAddress() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (java.net.SocketException e) {
            Log.w(ShellApp.TAG, "cannot list network interfaces: " + e);
        }
        return null;
    }

    /**
     * Validates the phone's JSON and turns it into the PWA's import-candidate shape. Returns null when
     * anything is missing or not acceptable; only http(s) URLs pass.
     */
    static String toCandidate(String body) {
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (RuntimeException e) {
            return null;
        }
        if (!(parsed instanceof Map<?, ?>)) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> in = (Map<String, Object>) parsed;
        String type = field(in, "type");
        String name = field(in, "name");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("confidence", "high");
        if (name != null) out.put("suggestedTitle", name);
        if ("m3u".equals(type)) {
            String link = httpUrl(field(in, "url"));
            if (link == null) return null;
            out.put("kind", "m3u-url");
            out.put("url", link);
        } else if ("xtream".equals(type)) {
            String server = httpUrl(field(in, "serverUrl"));
            String user = field(in, "username");
            String pass = field(in, "password");
            if (server == null || user == null || pass == null) return null;
            out.put("kind", "xtream");
            out.put("serverUrl", server);
            out.put("username", user);
            out.put("password", pass);
        } else if ("stalker".equals(type)) {
            String portal = httpUrl(field(in, "portalUrl"));
            String mac = field(in, "macAddress");
            if (portal == null || mac == null) return null;
            out.put("kind", "stalker");
            out.put("portalUrl", portal);
            out.put("macAddress", mac);
        } else {
            return null;
        }
        return Json.write(out);
    }

    private static String field(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (!(value instanceof String)) return null;
        String text = ((String) value).trim();
        return text.isEmpty() || text.length() > MAX_FIELD ? null : text;
    }

    private static String httpUrl(String value) {
        if (value == null) return null;
        try {
            java.net.URI uri = new java.net.URI(value);
            String scheme = uri.getScheme();
            if (uri.getHost() == null || scheme == null) return null;
            if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) return null;
            return value;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    /** The listener the phone talks to: a form on GET, the answer on POST. Nothing else is served. */
    private final class LanServer extends NanoHTTPD {
        LanServer() {
            super(0); // every interface, any free port
        }

        @Override
        public Response serve(IHTTPSession session) {
            String uri = session.getUri();
            try {
                if (Method.GET.equals(session.getMethod()) && tokenMatches(uri.substring(1))) {
                    Response page = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE);
                    page.addHeader("Cache-Control", "no-store");
                    page.addHeader("Referrer-Policy", "no-referrer");
                    return page;
                }
                if (Method.POST.equals(session.getMethod()) && uri.endsWith("/submit") && uri.length() > 8
                        && tokenMatches(uri.substring(1, uri.length() - "/submit".length()))) {
                    String length = session.getHeaders().get("content-length");
                    int declared;
                    try {
                        declared = length == null ? 0 : Integer.parseInt(length.trim());
                    } catch (NumberFormatException e) {
                        return reply(Response.Status.BAD_REQUEST, "Bad request");
                    }
                    if (declared <= 0 || declared > MAX_BODY) return reply(Response.Status.BAD_REQUEST, "Bad request");
                    byte[] data = new byte[declared];
                    InputStream in = session.getInputStream();
                    int off = 0;
                    while (off < declared) {
                        int read = in.read(data, off, declared - off);
                        if (read == -1) break;
                        off += read;
                    }
                    String candidate = toCandidate(new String(data, 0, off, "UTF-8"));
                    if (candidate == null) return reply(Response.Status.BAD_REQUEST, "Check the details and try again");
                    if (!accept(candidate)) return reply(Response.Status.NOT_FOUND, "This code has expired");
                    return reply(Response.Status.OK, "ok");
                }
            } catch (IOException | RuntimeException e) {
                Log.w(ShellApp.TAG, "phone setup request failed: " + e);
                return reply(Response.Status.INTERNAL_ERROR, "Error");
            }
            return reply(Response.Status.NOT_FOUND, "Not found");
        }

        private Response reply(Response.IStatus status, String text) {
            Response response = newFixedLengthResponse(status, "text/plain; charset=utf-8", text);
            response.addHeader("Connection", "close");
            return response;
        }
    }

    private static final String PAGE = "<!doctype html><html lang=en><meta charset=utf-8>"
        + "<meta name=viewport content='width=device-width,initial-scale=1'>"
        + "<meta name=referrer content=no-referrer><title>Add to TV</title>"
        + "<style>body{font:16px system-ui,sans-serif;margin:0;padding:20px;background:#111827;color:#e5e7eb}"
        + "h1{font-size:20px;margin:0 0 16px}label{display:block;margin:14px 0 6px;font-size:14px;color:#9ca3af}"
        + "input,select,button{width:100%;box-sizing:border-box;font-size:16px;padding:12px;border-radius:10px;border:1px solid #374151;background:#1f2937;color:#f9fafb}"
        + "button{background:#60a5fa;color:#0b1220;border:0;font-weight:600;margin-top:22px}"
        + "#msg{margin-top:16px;font-size:15px}.hide{display:none}</style>"
        + "<h1>Add a source to your TV</h1><form id=f autocomplete=off>"
        + "<label>Source type</label><select id=type><option value=m3u>M3U link</option>"
        + "<option value=xtream>Xtream Codes</option><option value=stalker>Stalker portal</option></select>"
        + "<label>Name (optional)</label><input id=name maxlength=100>"
        + "<div data-t=m3u><label>Playlist URL</label><input id=url type=url inputmode=url placeholder='https://'></div>"
        + "<div data-t=xtream class=hide><label>Server URL</label><input id=serverUrl type=url inputmode=url placeholder='http://host:port'>"
        + "<label>Username</label><input id=username autocapitalize=off><label>Password</label><input id=password type=password autocapitalize=off></div>"
        + "<div data-t=stalker class=hide><label>Portal URL</label><input id=portalUrl type=url inputmode=url placeholder='http://host/c/'>"
        + "<label>MAC address</label><input id=macAddress autocapitalize=characters placeholder='00:1A:79:xx:xx:xx'></div>"
        + "<button type=submit>Send to TV</button><p id=msg role=status></p></form>"
        + "<script>var t=document.getElementById('type');function show(){document.querySelectorAll('[data-t]').forEach(function(d){"
        + "d.classList.toggle('hide',d.getAttribute('data-t')!==t.value)})}t.onchange=show;"
        + "document.getElementById('f').onsubmit=function(e){e.preventDefault();var m=document.getElementById('msg');"
        + "var o={type:t.value,name:document.getElementById('name').value};"
        + "['url','serverUrl','username','password','portalUrl','macAddress'].forEach(function(k){"
        + "var el=document.getElementById(k);if(el&&el.closest('[data-t]').getAttribute('data-t')===t.value)o[k]=el.value});"
        + "m.textContent='Sending...';fetch(location.pathname.replace(/\\/$/,'')+'/submit',{method:'POST',"
        + "headers:{'Content-Type':'application/json'},body:JSON.stringify(o)}).then(function(r){return r.text().then(function(x){"
        + "m.textContent=r.ok?'Sent. Check your TV and confirm to add it.':x})}).catch(function(){m.textContent='Could not reach the TV.'})};"
        + "</script></html>";
}
