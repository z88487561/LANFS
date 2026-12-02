package com.k.phonefileserver.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Minimal HTTP/1.1 server (no external dependencies, no Android imports so it can be tested on a plain JVM).
 * Supports keep-alive, Content-Length bodies and streamed responses. Chunked request bodies are not supported.
 */
public final class HttpServer {

    public interface Handler {
        void handle(Request req, Response res) throws Exception;
    }

    // ---------------------------------------------------------------- Request

    public static final class Request {
        public final String method;
        /** URL-decoded path, always starts with '/'. */
        public final String path;
        public final Map<String, String> query;
        /** Header names are lower-case. */
        public final Map<String, String> headers;
        /** Body stream, bounded to Content-Length. Empty when there is no body. */
        public final InputStream body;
        public final long contentLength;
        public final String remoteAddress;
        private final OutputStream out;
        private boolean continuePending;

        Request(String method, String path, Map<String, String> query, Map<String, String> headers,
                InputStream body, long contentLength, String remoteAddress, OutputStream out) {
            this.out = out;
            String expect = headers.get("expect");
            this.continuePending = expect != null && expect.equalsIgnoreCase("100-continue") && contentLength > 0;
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
            this.contentLength = contentLength;
            this.remoteAddress = remoteAddress;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        /**
         * Call right before reading the body. If the client sent "Expect: 100-continue" this tells it to
         * start sending; handlers that reject a request without calling this never make the client upload.
         */
        public void acceptBody() throws IOException {
            if (continuePending) {
                continuePending = false;
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }

        public String cookie(String name) {
            String raw = header("cookie");
            if (raw == null) return null;
            for (String part : raw.split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                if (part.substring(0, eq).trim().equals(name)) return part.substring(eq + 1).trim();
            }
            return null;
        }
    }

    // --------------------------------------------------------------- Response

    public static final class Response {
        private final OutputStream out;
        private final boolean headOnly;
        private final boolean keepAliveRequested;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final List<String> cookies = new ArrayList<>();
        private boolean sent;
        private boolean broken;

        Response(OutputStream out, boolean headOnly, boolean keepAliveRequested) {
            this.out = out;
            this.headOnly = headOnly;
            this.keepAliveRequested = keepAliveRequested;
        }

        public boolean isSent() {
            return sent;
        }

        public void header(String name, String value) {
            headers.put(name, value);
        }

        /** Adds a raw Set-Cookie value, e.g. "a=b; Path=/; HttpOnly". */
        public void cookie(String raw) {
            cookies.add(raw);
        }

        public void send(int status, String contentType, byte[] body) throws IOException {
            writeHead(status, contentType, body.length);
            if (!headOnly) out.write(body);
            sent = true;
        }

        public void text(int status, String message) throws IOException {
            send(status, "text/plain; charset=utf-8", message.getBytes(StandardCharsets.UTF_8));
        }

        public void json(int status, String json) throws IOException {
            send(status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
        }

        public void redirect(String location) throws IOException {
            header("Location", location);
            send(302, "text/plain; charset=utf-8", new byte[0]);
        }

        /** Sends exactly {@code length} bytes from {@code in}. Throws if the source ends early. */
        public void sendStream(int status, String contentType, InputStream in, long length) throws IOException {
            writeHead(status, contentType, length);
            sent = true;
            if (headOnly || length == 0) return;
            byte[] buf = new byte[64 * 1024];
            long remaining = length;
            try {
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) {
                        broken = true;
                        throw new IOException("source ended early");
                    }
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            } catch (IOException e) {
                broken = true;
                throw e;
            }
        }

        public OutputStream beginChunked(int status, String contentType) throws IOException {
            writeChunkedHead(status, contentType);
            sent = true;
            return new ChunkedOutputStream(out, this);
        }

        private void writeHead(int status, String contentType, long length) throws IOException {
            writeHead(status, contentType, length, false);
        }

        private void writeChunkedHead(int status, String contentType) throws IOException {
            writeHead(status, contentType, 0, true);
        }

        private void writeHead(int status, String contentType, long length, boolean chunked) throws IOException {
            StringBuilder sb = new StringBuilder(256);
            sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
            sb.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n");
            sb.append("Server: LANFS\r\n");
            if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n");
            if (chunked) sb.append("Transfer-Encoding: chunked\r\n");
            else sb.append("Content-Length: ").append(length).append("\r\n");
            sb.append("Connection: ").append(keepAliveRequested ? "keep-alive" : "close").append("\r\n");
            sb.append("X-Content-Type-Options: nosniff\r\n");
            for (Map.Entry<String, String> h : headers.entrySet()) {
                sb.append(h.getKey()).append(": ").append(sanitize(h.getValue())).append("\r\n");
            }
            for (String c : cookies) sb.append("Set-Cookie: ").append(sanitize(c)).append("\r\n");
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            sent = true;
        }

        private static final class ChunkedOutputStream extends OutputStream {
            private static final int BUFFER_SIZE = 8192;
            private final OutputStream out;
            private final Response response;
            private final byte[] buffer = new byte[BUFFER_SIZE];
            private int count;
            private boolean closed;

            ChunkedOutputStream(OutputStream out, Response response) {
                this.out = out;
                this.response = response;
            }

            @Override
            public void write(int value) throws IOException {
                ensureOpen();
                buffer[count++] = (byte) value;
                if (count == buffer.length) writeChunk();
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                ensureOpen();
                while (length > 0) {
                    int copied = Math.min(length, buffer.length - count);
                    System.arraycopy(bytes, offset, buffer, count, copied);
                    count += copied;
                    offset += copied;
                    length -= copied;
                    if (count == buffer.length) writeChunk();
                }
            }

            @Override
            public void flush() throws IOException {
                ensureOpen();
                writeChunk();
                out.flush();
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                try {
                    writeChunk();
                    out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    closed = true;
                } catch (IOException e) {
                    response.broken = true;
                    throw e;
                }
            }

            private void ensureOpen() throws IOException {
                if (closed) throw new IOException("stream closed");
            }

            private void writeChunk() throws IOException {
                if (count == 0) return;
                try {
                    out.write(Integer.toHexString(count).getBytes(StandardCharsets.US_ASCII));
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.write(buffer, 0, count);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    count = 0;
                } catch (IOException e) {
                    response.broken = true;
                    throw e;
                }
            }
        }

        private static String sanitize(String v) {
            return v.replace("\r", "").replace("\n", "");
        }
    }

    public static String httpDate(long millis) {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date(millis));
    }

    static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 302: return "Found";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 507: return "Insufficient Storage";
            default: return "Status";
        }
    }

    // ----------------------------------------------------------------- Server

    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADERS = 100;

    private final int port;
    private final Handler handler;
    private final Set<Socket> open = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>()); // newKeySet() needs API 24
    private final Metrics metrics = new Metrics();
    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService pool;

    public HttpServer(int port, Handler handler) {
        this.port = port;
        this.handler = handler;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public int getListeningPort() {
        ServerSocket current = serverSocket;
        return current == null ? port : current.getLocalPort();
    }

    public static final class Metrics {
        private final AtomicLong receivedBytes = new AtomicLong();
        private final AtomicLong sentBytes = new AtomicLong();
        private volatile Set<Socket> connections;

        private void setConnections(Set<Socket> connections) {
            this.connections = connections;
        }

        public long getReceivedBytes() {
            return receivedBytes.get();
        }

        public long getSentBytes() {
            return sentBytes.get();
        }

        public int getConnectionCount() {
            Set<Socket> current = connections;
            return current == null ? 0 : current.size();
        }

        public int getClientCount() {
            Set<Socket> current = connections;
            if (current == null) return 0;
            Set<String> clients = new HashSet<>();
            for (Socket socket : current) {
                if (!socket.isClosed() && socket.getInetAddress() != null) {
                    clients.add(socket.getInetAddress().getHostAddress());
                }
            }
            return clients.size();
        }
    }

    /** Binds 0.0.0.0:port. Throws (e.g. BindException) if the port is unavailable. */
    public synchronized void start() throws IOException {
        if (running) return;
        metrics.setConnections(open);
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        serverSocket = ss;
        pool = Executors.newCachedThreadPool();
        running = true;
        Thread t = new Thread(this::acceptLoop, "pfs-accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        for (Socket s : open) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        open.clear();
        if (pool != null) pool.shutdownNow();
    }

    public boolean isRunning() {
        return running;
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = serverSocket.accept();
                open.add(s);
                pool.execute(() -> serve(s));
            } catch (IOException e) {
                if (!running) return;
            } catch (RuntimeException e) {
                if (!running) return;
            }
        }
    }

    private void serve(Socket socket) {
        try {
            socket.setSoTimeout(60_000);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(
                    new CountingInputStream(socket.getInputStream(), metrics.receivedBytes), 16 * 1024);
            OutputStream out = new BufferedOutputStream(
                    new CountingOutputStream(socket.getOutputStream(), metrics.sentBytes), 64 * 1024);
            String remote = socket.getInetAddress() == null ? "" : socket.getInetAddress().getHostAddress();
            while (running) {
                Request req;
                try {
                    req = parse(in, out, remote);
                } catch (BadRequest e) {
                    Response r = new Response(out, false, false);
                    r.text(e.status, e.getMessage());
                    out.flush();
                    return;
                }
                if (req == null) return; // client closed

                String conn = req.header("connection");
                boolean keepAlive = conn == null || !conn.equalsIgnoreCase("close");
                Response res = new Response(out, req.method.equals("HEAD"), keepAlive);
                try {
                    handler.handle(req, res);
                    if (!res.isSent()) res.text(404, "Not found");
                } catch (IOException e) {
                    return; // client went away mid-response
                } catch (Exception e) {
                    if (!res.isSent()) {
                        res.text(500, "Internal error");
                    } else {
                        return;
                    }
                }
                out.flush();
                if (res.broken || !keepAlive) return;

                // Discard any unread request body so the next request parses cleanly.
                if (!drain(req.body, 1024 * 1024)) return;
            }
        } catch (IOException ignored) {
            // timeouts and resets are normal
        } finally {
            open.remove(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private final AtomicLong counter;

        CountingInputStream(InputStream in, AtomicLong counter) {
            super(in);
            this.counter = counter;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) counter.incrementAndGet();
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = super.read(bytes, offset, length);
            if (count > 0) counter.addAndGet(count);
            return count;
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private final AtomicLong counter;

        CountingOutputStream(OutputStream out, AtomicLong counter) {
            super(out);
            this.counter = counter;
        }

        @Override
        public void write(int value) throws IOException {
            out.write(value);
            counter.incrementAndGet();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
            counter.addAndGet(length);
        }
    }

    private static boolean drain(InputStream body, long limit) throws IOException {
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = body.read(buf)) > 0) {
            total += n;
            if (total > limit) return false;
        }
        return true;
    }

    private static final class BadRequest extends Exception {
        final int status;

        BadRequest(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static Request parse(InputStream in, OutputStream out, String remote) throws IOException, BadRequest {
        String line = readLine(in);
        if (line == null) return null;
        while (line.isEmpty()) { // tolerate stray blank lines between requests
            line = readLine(in);
            if (line == null) return null;
        }
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) throw new BadRequest(400, "Bad request line");
        String method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];

        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 0; ; i++) {
            String h = readLine(in);
            if (h == null) return null;
            if (h.isEmpty()) break;
            if (i >= MAX_HEADERS) throw new BadRequest(400, "Too many headers");
            int colon = h.indexOf(':');
            if (colon <= 0) throw new BadRequest(400, "Bad header");
            headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
        }

        if (headers.containsKey("transfer-encoding")) throw new BadRequest(501, "Chunked bodies not supported");
        long len = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                len = Long.parseLong(cl);
            } catch (NumberFormatException e) {
                throw new BadRequest(400, "Bad Content-Length");
            }
            if (len < 0) throw new BadRequest(400, "Bad Content-Length");
        }

        String rawPath = target;
        String rawQuery = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            rawPath = target.substring(0, q);
            rawQuery = target.substring(q + 1);
        }
        if (!rawPath.startsWith("/")) throw new BadRequest(400, "Bad path");
        String path;
        try {
            // '+' is a literal plus in a path, so protect it from URLDecoder.
            path = URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8");
        } catch (IllegalArgumentException e) {
            throw new BadRequest(400, "Bad path encoding");
        }
        return new Request(method, path, parseQuery(rawQuery), headers, new BoundedStream(in, len), len, remote, out);
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : parseQueryValues(raw).entrySet()) {
            List<String> values = e.getValue();
            if (!values.isEmpty()) m.put(e.getKey(), values.get(values.size() - 1));
        }
        return m;
    }

    static Map<String, List<String>> parseQueryValues(String raw) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        if (raw.isEmpty()) return m;
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                String key = URLDecoder.decode(k, "UTF-8");
                List<String> values = m.get(key);
                if (values == null) {
                    values = new ArrayList<>();
                    m.put(key, values);
                }
                values.add(URLDecoder.decode(v, "UTF-8"));
            } catch (Exception ignored) {
                // skip malformed pair
            }
        }
        return m;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                byte[] b = buf.toByteArray();
                int n = b.length;
                if (n > 0 && b[n - 1] == '\r') n--;
                return new String(b, 0, n, StandardCharsets.ISO_8859_1);
            }
            buf.write(c);
            if (buf.size() > MAX_LINE) throw new IOException("line too long");
        }
        return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** Stream that yields at most {@code remaining} bytes of the underlying connection. */
    private static final class BoundedStream extends InputStream {
        private final InputStream in;
        private long remaining;

        BoundedStream(InputStream in, long remaining) {
            this.in = in;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), remaining);
        }
    }
}
