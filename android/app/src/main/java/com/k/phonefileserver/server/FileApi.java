package com.k.phonefileserver.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.security.SecureRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Routes: GET / (panel), GET /api/info, GET /api/list, GET /api/download, GET /api/thumb, GET /api/search.
 * Delete / rename / upload are added in a later step; the {@code readOnly} flag is already wired in.
 * No Android imports, so this runs on a plain JVM for testing.
 */
public final class FileApi implements HttpServer.Handler {

    public static final class PendingApproval {
        public final String id;
        public final String address;
        public final String userAgent;
        public final long createdAt;

        PendingApproval(String id, String address, String userAgent, long createdAt) {
            this.id = id;
            this.address = address;
            this.userAgent = userAgent;
            this.createdAt = createdAt;
        }
    }

    private static final class Session {
        final boolean writable;
        final long expiresAt;
        Session(boolean writable, long expiresAt) { this.writable = writable; this.expiresAt = expiresAt; }
    }

    private static final Map<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<>();
    private static final Map<String, String> approvalResults = new ConcurrentHashMap<>();
    private static final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private static volatile boolean disconnected = false;
    private static final SecureRandom random = new SecureRandom();
    private static final String PENDING_COOKIE = "lanfs_pending";
    private static final String SESSION_COOKIE = "lanfs_session";

    private static String randomId(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(Character.forDigit((x & 0xf), 16)).append(Character.forDigit(((x >>> 4) & 0xf), 16));
        return s.toString();
    }

    public static List<PendingApproval> pendingApprovals() {
        long cutoff = System.currentTimeMillis() - 5 * 60 * 1000L;
        pendingApprovals.entrySet().removeIf(e -> e.getValue().createdAt < cutoff);
        return new ArrayList<>(pendingApprovals.values());
    }

    public static void resetServerAccess() {
        disconnected = false;
        pendingApprovals.clear();
        approvalResults.clear();
        sessions.clear();
    }

    public static void disconnectAll() {
        disconnected = true;
        pendingApprovals.clear();
        approvalResults.clear();
        sessions.clear();
    }

    public static void allowConnections() {
        disconnected = false;
        pendingApprovals.clear();
        approvalResults.clear();
        sessions.clear();
    }

    public static boolean isDisconnected() {
        return disconnected;
    }

    public static int connectedSessionCount() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().expiresAt <= now);
        return sessions.size();
    }

    public static boolean approve(String id, boolean writable, int minutes) {
        if (disconnected) return false;
        PendingApproval pending = pendingApprovals.get(id);
        if (pending == null) return false;
        int duration = Math.max(1, Math.min(30, minutes));
        approvalResults.put(id, randomId(24));
        approvalResults.put(id + ":writable", writable ? "1" : "0");
        approvalResults.put(id + ":expires", String.valueOf(System.currentTimeMillis() + duration * 60 * 1000L));
        return true;
    }

    public static boolean reject(String id) {
        if (disconnected) return false;
        if (!pendingApprovals.containsKey(id)) return false;
        approvalResults.put(id, "rejected");
        return true;
    }

    public interface Assets {
        /** Returns the file bytes, or null if it does not exist. Path is relative, e.g. "panel/index.html". */
        byte[] read(String path) throws IOException;
    }

    public interface Thumbnailer {
        /** Returns a cached JPEG thumbnail file for the image/video, or null if it cannot be made. */
        File thumb(File src, int size) throws IOException;
    }

    /** Notified after files are created, renamed or deleted (Android uses it to refresh the media index). */
    public interface ChangeListener {
        void changed(String... paths);
    }

    public static final String VERSION = "0.3.0";
    private static final String COOKIE = "pfs_t";
    private static final int MAX_ARCHIVE_REQUEST_BYTES = 4_194_304;
    private static final int MAX_ARCHIVE_ROOTS = 10000;
    private static final int MAX_ARCHIVE_ENTRIES = 50000;

    private final File root;
    private final String rootCanonical;
    private final String token;
    private final boolean readOnly;
    private final String deviceName;
    private final Assets assets;
    private final Thumbnailer thumbs;
    private final ChangeListener listener;
    private HttpServer.Metrics metrics;

    public FileApi(File root, String token, boolean readOnly, String deviceName, Assets assets,
                   Thumbnailer thumbs, ChangeListener listener) throws IOException {
        resetServerAccess();
        this.root = root.getCanonicalFile();
        this.rootCanonical = this.root.getPath();
        this.token = token;
        this.readOnly = readOnly;
        this.deviceName = deviceName;
        this.assets = assets;
        this.thumbs = thumbs;
        this.listener = listener;
    }

    public void setMetrics(HttpServer.Metrics metrics) {
        this.metrics = metrics;
    }

    @Override
    public void handle(HttpServer.Request req, HttpServer.Response res) throws Exception {
        if (disconnected && req.path.equals("/api/approval/status")) {
            res.json(403, "{\"status\":\"disconnected\"}");
            return;
        }
        if (req.path.equals("/api/approval/status")) {
            approvalStatus(req, res);
            return;
        }
        if (req.method.equals("POST") && req.path.equals("/api/archive")) {
            String legacyCookie = req.header("cookie");
            if (!sessionAuthorized(req) && (legacyCookie == null || !legacyCookie.contains(COOKIE + "=" + token))) {
                res.json(401, "{\"error\":\"unauthorized\"}");
                return;
            }
            res.header("Cache-Control", "no-store");
            archive(req, res);
            return;
        }
        if (!req.method.equals("GET") && !req.method.equals("HEAD")) {
            handleWrite(req, res);
            return;
        }
        String p = req.path;

        if (p.equals("/") || p.equals("/index.html")) {
            res.header("Cache-Control", "no-store");
            if (disconnected) {
                res.send(403, "text/html; charset=utf-8",
                        "<!doctype html><html lang=\"zh-Hant\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>已全部斷線</title><body style=\"font-family:system-ui,'Noto Sans TC',sans-serif;padding:2rem\"><h1>已全部斷線</h1><p>手機端已封鎖此伺服器的新連線。</p></body></html>".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!sessionAuthorized(req)) {
                String pendingId = req.cookie(PENDING_COOKIE);
                if (pendingId == null || !pendingApprovals.containsKey(pendingId)) {
                    pendingId = randomId(12);
                    pendingApprovals.put(pendingId, new PendingApproval(pendingId,
                            req.remoteAddress, req.header("user-agent"), System.currentTimeMillis()));
                }
                res.cookie(PENDING_COOKIE + "=" + pendingId + "; Path=/; HttpOnly; SameSite=Strict");
                res.send(200, "text/html; charset=utf-8", APPROVAL_PAGE.getBytes(StandardCharsets.UTF_8));
                return;
            }
            byte[] page = assets.read("panel/index.html");
            if (page == null) {
                res.text(500, "panel/index.html missing from app assets");
                return;
            }
            res.send(200, "text/html; charset=utf-8", page);
            return;
        }

        if (p.equals("/favicon.ico")) {
            res.send(204, null, new byte[0]);
            return;
        }

        if (p.startsWith("/api/")) {
            if (!sessionAuthorized(req)) {
                res.json(401, "{\"error\":\"unauthorized\"}");
                return;
            }
            res.header("Cache-Control", "no-store");
            switch (p) {
                case "/api/info":
                    info(req, res);
                    return;
                case "/api/status":
                    transferStatus(res);
                    return;
                case "/api/list":
                    list(req, res);
                    return;
                case "/api/download":
                    download(req, res);
                    return;
                case "/api/thumb":
                    thumb(req, res);
                    return;
                case "/api/search":
                    search(req, res);
                    return;
                default:
                    res.json(404, "{\"error\":\"not_found\"}");
                    return;
            }
        }
        res.text(404, "Not found");
    }

    // ------------------------------------------------------------------ auth

    private boolean authorized(HttpServer.Request req) {
        return sessionAuthorized(req);
    }

    private boolean sessionAuthorized(HttpServer.Request req) {
        if (disconnected) return false;
        String id = req.cookie(SESSION_COOKIE);
        if (id == null) return false;
        Session session = sessions.get(id);
        if (session != null) {
            if (session.expiresAt <= System.currentTimeMillis()) {
                sessions.remove(id);
                return false;
            }
            return true;
        }
        String c = req.cookie(COOKIE);
        if (c != null && c.equals(token)) return true;
        String h = req.header("x-token");
        if (h != null && h.equals(token)) return true;
        String q = req.query.get("t");
        return q != null && q.equals(token);
    }

    private boolean sessionWritable(HttpServer.Request req) {
        String id = req.cookie(SESSION_COOKIE);
        Session session = id == null ? null : sessions.get(id);
        if (session != null) return session.writable && session.expiresAt > System.currentTimeMillis();
        String c = req.cookie(COOKIE), h = req.header("x-token");
        return !readOnly && ((c != null && same(c, token)) || (h != null && same(h, token)));
    }

    private void approvalStatus(HttpServer.Request req, HttpServer.Response res) throws Exception {
        if (disconnected) {
            res.json(403, "{\"status\":\"disconnected\"}");
            return;
        }
        String id = req.cookie(PENDING_COOKIE);
        if (id == null) {
            res.json(404, "{\"status\":\"not_found\"}");
            return;
        }
        String result = approvalResults.get(id);
        if ("rejected".equals(result)) {
            pendingApprovals.remove(id);
            res.json(200, "{\"status\":\"rejected\"}");
            return;
        }
        if (result == null) {
            res.json(200, "{\"status\":\"pending\"}");
            return;
        }
        boolean writable = "1".equals(approvalResults.get(id + ":writable"));
        long expires = Long.parseLong(approvalResults.get(id + ":expires"));
        sessions.put(result, new Session(writable, expires));
        res.cookie(SESSION_COOKIE + "=" + result + "; Path=/; HttpOnly; SameSite=Strict");
        res.cookie(PENDING_COOKIE + "=; Path=/; HttpOnly; Max-Age=0");
        pendingApprovals.remove(id);
        approvalResults.remove(id);
        approvalResults.remove(id + ":writable");
        approvalResults.remove(id + ":expires");
        res.json(200, "{\"status\":\"approved\",\"writable\":" + writable + "}");
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // ----------------------------------------------------------------- paths

    /** Maps a client path like "/DCIM/Camera" to a real file inside the root, or null if it escapes the root. */
    private File resolve(String rel) {
        if (rel == null || rel.isEmpty()) rel = "/";
        if (rel.indexOf('\0') >= 0) return null;
        try {
            File f = new File(root, rel).getCanonicalFile();
            String cp = f.getPath();
            if (cp.equals(rootCanonical) || cp.startsWith(rootCanonical + File.separator)) return f;
        } catch (IOException ignored) {
        }
        return null;
    }

    /** Path shown to the client: relative to root, '/' separated, starting with '/'. */
    private String display(File f) {
        String cp = f.getPath();
        if (cp.equals(rootCanonical)) return "/";
        return cp.substring(rootCanonical.length()).replace(File.separatorChar, '/');
    }

    // ------------------------------------------------------------------ info

    private void info(HttpServer.Request req, HttpServer.Response res) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"app\":\"LANFS\",\"version\":\"").append(VERSION).append("\"");
        sb.append(",\"device\":").append(q(deviceName));
        sb.append(",\"readOnly\":").append(!sessionWritable(req));
        sb.append(",\"free\":").append(root.getFreeSpace());
        sb.append(",\"total\":").append(root.getTotalSpace());
        sb.append('}');
        res.json(200, sb.toString());
    }

    private void transferStatus(HttpServer.Response res) throws IOException {
        long received = metrics == null ? 0 : metrics.getReceivedBytes();
        long sent = metrics == null ? 0 : metrics.getSentBytes();
        int clients = metrics == null ? 0 : metrics.getClientCount();
        res.json(200, "{\"receivedBytes\":" + received + ",\"sentBytes\":" + sent
                + ",\"clients\":" + clients + "}");
    }

    // ------------------------------------------------------------------ list

    private void list(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.query.get("path"));
        if (dir == null) {
            res.json(403, "{\"error\":\"outside_root\"}");
            return;
        }
        if (!dir.exists()) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        if (!dir.isDirectory()) {
            res.json(400, "{\"error\":\"not_a_directory\"}");
            return;
        }
        File[] kids = dir.listFiles(VISIBLE);
        if (kids == null) {
            res.json(403, "{\"error\":\"cannot_read\"}");
            return;
        }
        Arrays.sort(kids, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean da = a.isDirectory(), db = b.isDirectory();
                if (da != db) return da ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        String here = display(dir);
        String parent = here.equals("/") ? null : display(dir.getParentFile());
        StringBuilder sb = new StringBuilder(kids.length * 96 + 128);
        sb.append("{\"path\":").append(q(here));
        sb.append(",\"parent\":").append(parent == null ? "null" : q(parent));
        sb.append(",\"entries\":[");
        boolean first = true;
        for (File k : kids) {
            if (!first) sb.append(',');
            first = false;
            boolean isDir = k.isDirectory();
            sb.append("{\"name\":").append(q(k.getName()));
            sb.append(",\"dir\":").append(isDir);
            sb.append(",\"size\":").append(isDir ? 0 : k.length());
            sb.append(",\"mtime\":").append(k.lastModified());
            sb.append('}');
        }
        sb.append("]}");
        res.json(200, sb.toString());
    }

    // -------------------------------------------------------------- download

    private void download(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = resolve(req.query.get("path"));
        if (f == null) {
            res.json(403, "{\"error\":\"outside_root\"}");
            return;
        }
        if (!f.isFile()) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        if (!f.canRead()) {
            res.json(403, "{\"error\":\"cannot_read\"}");
            return;
        }

        long len = f.length();
        long start = 0, end = len - 1;
        int status = 200;

        String range = req.header("range");
        if (range != null && range.startsWith("bytes=") && range.indexOf(',') < 0) {
            long[] r = parseRange(range.substring(6).trim(), len);
            if (r == null) {
                res.header("Content-Range", "bytes */" + len);
                res.json(416, "{\"error\":\"range_not_satisfiable\"}");
                return;
            }
            start = r[0];
            end = r[1];
            status = 206;
        }
        long count = len == 0 ? 0 : end - start + 1;

        boolean inline = "1".equals(req.query.get("inline"));
        String type = mime(f.getName());
        // An SVG opened as a page could run script with our origin's cookie; sandbox it.
        if (type.startsWith("image/svg")) res.header("Content-Security-Policy", "sandbox");
        res.header("Accept-Ranges", "bytes");
        res.header("Last-Modified", HttpServer.httpDate(f.lastModified()));
        res.header("Content-Disposition", disposition(f.getName(), inline));
        if (status == 206) res.header("Content-Range", "bytes " + start + "-" + end + "/" + len);

        try (FileInputStream in = new FileInputStream(f)) {
            if (start > 0) in.getChannel().position(start);
            res.sendStream(status, type, in, count);
        }
    }

    private static final class ArchiveProblem extends Exception {
        final int status;
        final String code;

        ArchiveProblem(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    private static final class ArchiveEntry {
        final File file;
        final String name;

        ArchiveEntry(File file, String name) {
            this.file = file;
            this.name = name;
        }
    }

    private void archive(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String contentType = req.header("content-type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            res.json(400, "{\"error\":\"bad_request\"}");
            return;
        }
        if (req.contentLength <= 0) {
            res.json(400, "{\"error\":\"bad_request\"}");
            return;
        }
        if (req.contentLength > MAX_ARCHIVE_REQUEST_BYTES) {
            res.json(413, "{\"error\":\"archive_too_large\"}");
            return;
        }

        req.acceptBody();
        ByteArrayOutputStream body = new ByteArrayOutputStream((int) req.contentLength);
        byte[] buffer = new byte[8192];
        long remaining = req.contentLength;
        while (remaining > 0) {
            int n = req.body.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (n < 0) throw new IOException("archive request interrupted");
            body.write(buffer, 0, n);
            remaining -= n;
        }

        Map<String, List<String>> fields = HttpServer.parseQueryValues(new String(body.toByteArray(), StandardCharsets.UTF_8));
        List<String> paths = fields.get("path");
        List<String> bases = fields.get("base");
        if (paths == null || paths.isEmpty() || bases == null || bases.isEmpty()) {
            res.json(400, "{\"error\":\"bad_request\"}");
            return;
        }
        if (paths.size() > MAX_ARCHIVE_ROOTS) {
            res.json(413, "{\"error\":\"archive_too_large\"}");
            return;
        }

        List<ArchiveEntry> entries;
        File base = resolve(bases.get(bases.size() - 1));
        try {
            entries = collectArchiveEntries(base, paths);
        } catch (ArchiveProblem e) {
            res.json(e.status, "{\"error\":" + q(e.code) + "}");
            return;
        }

        String filename = paths.size() == 1 && entries.get(0).file.isDirectory()
                ? entries.get(0).file.getName() + ".zip"
                : "LANFS-download.zip";
        res.header("Content-Disposition", disposition(filename, false));
        res.header("Cache-Control", "no-store");
        OutputStream chunked = res.beginChunked(200, "application/zip");
        try (ZipOutputStream zip = new ZipOutputStream(chunked)) {
            byte[] data = new byte[64 * 1024];
            for (ArchiveEntry entry : entries) {
                ZipEntry ze = new ZipEntry(entry.name);
                if (entry.file.lastModified() > 0) ze.setTime(entry.file.lastModified());
                zip.putNextEntry(ze);
                if (entry.file.isFile()) {
                    try (InputStream in = new FileInputStream(entry.file)) {
                        int n;
                        while ((n = in.read(data)) != -1) zip.write(data, 0, n);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private List<ArchiveEntry> collectArchiveEntries(File base, List<String> paths) throws ArchiveProblem {
        if (base == null) throw new ArchiveProblem(403, "outside_root");
        if (!base.isDirectory()) throw new ArchiveProblem(404, "not_found");
        if (!base.canRead()) throw new ArchiveProblem(403, "cannot_read");

        List<File> roots = new ArrayList<>();
        Set<String> selected = new HashSet<>();
        for (String path : paths) {
            File raw = new File(root, path);
            if (isSymlink(raw)) throw new ArchiveProblem(400, "symlink_unsupported");
            File item = resolve(path);
            if (item == null) throw new ArchiveProblem(403, "outside_root");
            if (!item.exists()) throw new ArchiveProblem(404, "not_found");
            if (!isWithin(base, item) || item.equals(base)) throw new ArchiveProblem(400, "bad_path");
            if (!item.canRead()) throw new ArchiveProblem(403, "cannot_read");
            if (selected.add(item.getPath())) roots.add(item);
        }

        List<ArchiveEntry> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int[] count = {0};
        for (File item : roots) {
            if (hasSelectedDirectoryAncestor(item, roots)) continue;
            String name = relativePath(base, item);
            collectArchiveEntry(item, name, entries, names, count);
        }
        if (entries.isEmpty()) throw new ArchiveProblem(400, "bad_request");
        return entries;
    }

    private static boolean isWithin(File parent, File child) {
        String p = parent.getPath(), c = child.getPath();
        return c.startsWith(p + File.separator);
    }

    private static boolean hasSelectedDirectoryAncestor(File item, List<File> roots) {
        for (File root : roots) {
            if (root.isDirectory() && !root.equals(item) && isWithin(root, item)) return true;
        }
        return false;
    }

    private static String relativePath(File base, File item) {
        String relative = item.getPath().substring(base.getPath().length() + 1);
        return relative.replace(File.separatorChar, '/');
    }

    private void collectArchiveEntry(File file, String name, List<ArchiveEntry> entries,
                                     Set<String> names, int[] count) throws ArchiveProblem {
        if (isSymlink(file)) throw new ArchiveProblem(400, "symlink_unsupported");
        if (!file.canRead()) throw new ArchiveProblem(403, "cannot_read");
        if (name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 || name.indexOf('\0') >= 0 || name.startsWith("/")) {
            throw new ArchiveProblem(400, "bad_archive_name");
        }
        for (String segment : name.split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new ArchiveProblem(400, "bad_archive_name");
        }
        if (file.isDirectory()) {
            String directoryName = name.endsWith("/") ? name : name + "/";
            addArchiveEntry(file, directoryName, entries, names, count);
            File[] children = file.listFiles(VISIBLE);
            if (children == null) throw new ArchiveProblem(403, "cannot_read");
            Arrays.sort(children, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File child : children) {
                collectArchiveEntry(child, directoryName + child.getName(), entries, names, count);
            }
        } else if (file.isFile()) {
            addArchiveEntry(file, name, entries, names, count);
        } else {
            throw new ArchiveProblem(400, "unsupported_file");
        }
    }

    private static void addArchiveEntry(File file, String name, List<ArchiveEntry> entries,
                                        Set<String> names, int[] count) throws ArchiveProblem {
        if (++count[0] > MAX_ARCHIVE_ENTRIES) throw new ArchiveProblem(413, "archive_too_large");
        if (!names.add(name)) throw new ArchiveProblem(400, "duplicate_archive_entry");
        entries.add(new ArchiveEntry(file, name));
    }

    /** Returns {start, end} (inclusive) or null when unsatisfiable. */
    static long[] parseRange(String spec, long len) {
        if (len <= 0) return null;
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        String a = spec.substring(0, dash).trim();
        String b = spec.substring(dash + 1).trim();
        try {
            long start, end;
            if (a.isEmpty()) { // suffix: last N bytes
                long n = Long.parseLong(b);
                if (n <= 0) return null;
                start = Math.max(0, len - n);
                end = len - 1;
            } else {
                start = Long.parseLong(a);
                end = b.isEmpty() ? len - 1 : Math.min(Long.parseLong(b), len - 1);
            }
            if (start < 0 || start > end || start >= len) return null;
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }


    // ----------------------------------------------------------- write API

    private static final java.io.FileFilter VISIBLE = new java.io.FileFilter() {
        @Override
        public boolean accept(File f) {
            return !isTempName(f.getName());
        }
    };

    private static boolean isTempName(String n) {
        return n.startsWith(".pfs-") && n.endsWith(".part");
    }

    private static boolean validName(String n) {
        if (n == null || n.isEmpty() || n.equals(".") || n.equals("..") || n.trim().isEmpty()) return false;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20) return false;
        }
        return n.getBytes(StandardCharsets.UTF_8).length <= 255 && !isTempName(n);
    }

    private void handleWrite(HttpServer.Request req, HttpServer.Response res) throws Exception {
        String m = req.method, p = req.path;
        if (!p.startsWith("/api/")) {
            res.header("Allow", "GET, HEAD");
            res.json(405, "{\"error\":\"method_not_allowed\"}");
            return;
        }
        if (!sessionAuthorized(req)) {
            res.json(401, "{\"error\":\"unauthorized\"}");
            return;
        }
        if (!sessionWritable(req)) {
            res.json(403, "{\"error\":\"read_only\"}");
            return;
        }
        // CSRF: a custom header forces a CORS preflight (which we never allow), and Origin must match Host.
        String origin = req.header("origin"), host = req.header("host");
        boolean originOk = origin == null
                || (host != null && origin.replaceFirst("^https?://", "").equalsIgnoreCase(host));
        if (!"1".equals(req.header("x-pfs")) || !originOk) {
            res.json(403, "{\"error\":\"bad_origin\"}");
            return;
        }
        res.header("Cache-Control", "no-store");

        if (m.equals("PUT") && p.equals("/api/upload")) upload(req, res);
        else if (m.equals("POST") && p.equals("/api/mkdir")) mkdir(req, res);
        else if (m.equals("POST") && p.equals("/api/rename")) rename(req, res);
        else if (m.equals("DELETE") && p.equals("/api/delete")) delete(req, res);
        else {
            res.json(404, "{\"error\":\"not_found\"}");
        }
    }

    private void changed(String... paths) {
        if (listener != null) {
            try {
                listener.changed(paths);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * Resolves a path to the entry itself (not following a final symlink): canonical parent + name.
     * Returns null for the root, for paths outside the root, or for odd names.
     */
    private File entry(String rel) {
        if (rel == null) return null;
        while (rel.length() > 1 && rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
        int idx = rel.lastIndexOf('/');
        if (idx < 0) return null;
        String name = rel.substring(idx + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('\0') >= 0) return null;
        File parent = resolve(idx == 0 ? "/" : rel.substring(0, idx));
        if (parent == null || !parent.isDirectory()) return null;
        return new File(parent, name);
    }

    private static boolean isSymlink(File f) {
        try {
            return !f.getCanonicalPath().equals(f.getAbsolutePath());
        } catch (IOException e) {
            return true;
        }
    }

    private static File uniqueName(File dir, String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            File f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private void upload(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.query.get("path"));
        if (dir == null) {
            res.json(403, "{\"error\":\"outside_root\"}");
            return;
        }
        if (!dir.isDirectory()) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        String name = req.query.get("name");
        if (!validName(name)) {
            res.json(400, "{\"error\":\"bad_name\"}");
            return;
        }
        String conflict = req.query.get("conflict");
        File target = new File(dir, name);
        if (target.exists()) {
            if (target.isDirectory()) {
                res.json(409, "{\"error\":\"is_directory\"}");
                return;
            }
            if ("overwrite".equals(conflict)) {
                // replaced below by renaming the finished temp file over it
            } else if ("rename".equals(conflict)) {
                target = uniqueName(dir, name);
            } else {
                res.json(409, "{\"error\":\"exists\"}");
                return;
            }
        }
        long len = req.contentLength;
        long usable = dir.getUsableSpace();
        if (usable > 0 && len > usable - 1_048_576L) {
            res.json(507, "{\"error\":\"no_space\"}");
            return;
        }

        req.acceptBody();
        File tmp = new File(dir, ".pfs-" + Long.toHexString(System.nanoTime()) + ".part");
        boolean ok = false;
        boolean writeFailed = false;
        long copied = 0;
        try {
            try (OutputStream os = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = req.body.read(buf)) > 0) { // a read failure means the client went away: propagate
                    try {
                        os.write(buf, 0, n);
                    } catch (IOException e) {
                        writeFailed = true;
                        break;
                    }
                    copied += n;
                }
            }
            if (writeFailed) {
                res.json(507, "{\"error\":\"write_failed\"}");
                return;
            }
            if (copied != len) throw new IOException("upload interrupted");
            String mt = req.query.get("mtime");
            if (mt != null) {
                try {
                    long ms = Long.parseLong(mt);
                    if (ms > 0) tmp.setLastModified(ms);
                } catch (NumberFormatException ignored) {
                }
            }
            if (!tmp.renameTo(target)) {
                res.json(500, "{\"error\":\"write_failed\"}");
                return;
            }
            ok = true;
        } finally {
            if (!ok) tmp.delete();
        }
        changed(target.getPath());
        res.json(200, "{\"ok\":true,\"name\":" + q(target.getName()) + ",\"size\":" + copied + "}");
    }

    private void mkdir(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.query.get("path"));
        if (dir == null) {
            res.json(403, "{\"error\":\"outside_root\"}");
            return;
        }
        if (!dir.isDirectory()) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        String name = req.query.get("name");
        if (!validName(name)) {
            res.json(400, "{\"error\":\"bad_name\"}");
            return;
        }
        File target = new File(dir, name);
        if (target.exists()) {
            res.json(409, "{\"error\":\"exists\"}");
            return;
        }
        if (!target.mkdir()) {
            res.json(500, "{\"error\":\"mkdir_failed\"}");
            return;
        }
        changed(target.getPath());
        res.json(200, "{\"ok\":true,\"name\":" + q(name) + "}");
    }

    private void rename(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File src = entry(req.query.get("path"));
        if (src == null) {
            res.json(400, "{\"error\":\"bad_path\"}");
            return;
        }
        if (!src.exists() && !isSymlink(src)) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        String to = req.query.get("to");
        if (!validName(to)) {
            res.json(400, "{\"error\":\"bad_name\"}");
            return;
        }
        if (src.getName().equals(to)) {
            res.json(200, "{\"ok\":true,\"name\":" + q(to) + "}");
            return;
        }
        File target = new File(src.getParentFile(), to);
        // A case-only change ("a.txt" -> "A.txt") looks like a collision on case-insensitive storage.
        if (target.exists() && !src.getName().equalsIgnoreCase(to)) {
            res.json(409, "{\"error\":\"exists\"}");
            return;
        }
        boolean wasDir = src.isDirectory();
        String from = src.getPath();
        if (!src.renameTo(target)) {
            res.json(500, "{\"error\":\"rename_failed\"}");
            return;
        }
        if (wasDir) changed(target.getPath()); else changed(from, target.getPath());
        res.json(200, "{\"ok\":true,\"name\":" + q(to) + "}");
    }

    private void delete(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = entry(req.query.get("path"));
        if (f == null) {
            res.json(400, "{\"error\":\"bad_path\"}");
            return;
        }
        boolean link = isSymlink(f);
        if (!f.exists() && !link) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        ArrayList<String> gone = new ArrayList<>();
        int count = 0;
        boolean failed = false;
        if (f.isDirectory() && !link) {
            String[] kids = f.list();
            if (kids != null && kids.length > 0 && !"1".equals(req.query.get("recursive"))) {
                res.json(409, "{\"error\":\"not_empty\"}");
                return;
            }
            int[] counter = new int[1];
            failed = !deleteTree(f, gone, counter);
            count = counter[0];
        } else {
            if (f.delete()) {
                count = 1;
                gone.add(f.getPath());
            } else {
                failed = true;
            }
        }
        if (!gone.isEmpty()) changed(gone.toArray(new String[0]));
        if (failed) {
            res.json(500, "{\"error\":\"delete_failed\",\"deleted\":" + count + "}");
            return;
        }
        res.json(200, "{\"ok\":true,\"deleted\":" + count + "}");
    }

    /** Deletes a directory tree without following symlinks. Returns false if anything could not be removed. */
    private static boolean deleteTree(File dir, ArrayList<String> gone, int[] counter) {
        boolean ok = true;
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory() && !isSymlink(k)) {
                    if (!deleteTree(k, gone, counter)) ok = false;
                } else if (k.delete()) {
                    counter[0]++;
                    if (gone.size() < 2000) gone.add(k.getPath());
                } else {
                    ok = false;
                }
            }
        }
        if (ok && dir.delete()) {
            counter[0]++;
            return true;
        }
        return false;
    }

    // ----------------------------------------------------------------- thumb

    private static boolean isMedia(String name) {
        String k = kindOf(name);
        return k.equals("image") || k.equals("video");
    }

    static String kindOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return "other";
        String e = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (e) {
            case "jpg": case "jpeg": case "png": case "webp": case "gif": case "bmp": case "heic": case "heif":
                return "image";
            case "mp4": case "m4v": case "mkv": case "webm": case "mov": case "3gp": case "avi":
                return "video";
            default:
                return "other";
        }
    }

    private void thumb(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = resolve(req.query.get("path"));
        if (thumbs == null || f == null || !f.isFile() || !isMedia(f.getName())) {
            res.json(404, "{\"error\":\"no_thumbnail\"}");
            return;
        }
        int size = 256;
        try {
            String sv = req.query.get("s");
            if (sv != null) size = Math.max(64, Math.min(512, Integer.parseInt(sv)));
        } catch (NumberFormatException ignored) {
        }
        File t;
        try {
            t = thumbs.thumb(f, size);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            t = null;
        }
        if (t == null || !t.isFile()) {
            res.json(404, "{\"error\":\"no_thumbnail\"}");
            return;
        }
        // The panel puts the file's mtime in the URL, so a changed file gets a new URL.
        res.header("Cache-Control", "private, max-age=604800, immutable");
        try (FileInputStream in = new FileInputStream(t)) {
            res.sendStream(200, "image/jpeg", in, t.length());
        }
    }

    // ---------------------------------------------------------------- search

    private static final int SEARCH_MAX_RESULTS = 300;
    private static final int SEARCH_MAX_VISITED = 50000;
    private static final long SEARCH_MAX_MILLIS = 5000;

    private void search(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File base = resolve(req.query.get("path"));
        String q = req.query.get("q");
        if (base == null) {
            res.json(403, "{\"error\":\"outside_root\"}");
            return;
        }
        if (!base.isDirectory()) {
            res.json(404, "{\"error\":\"not_found\"}");
            return;
        }
        if (q == null || q.trim().isEmpty()) {
            res.json(400, "{\"error\":\"empty_query\"}");
            return;
        }
        String needle = q.trim().toLowerCase(Locale.ROOT);

        java.util.ArrayDeque<File> queue = new java.util.ArrayDeque<>();
        queue.add(base);
        StringBuilder sb = new StringBuilder();
        int found = 0, visited = 0;
        boolean truncated = false;
        long deadline = System.currentTimeMillis() + SEARCH_MAX_MILLIS;

        walk:
        while (!queue.isEmpty()) {
            File dir = queue.poll();
            File[] kids = dir.listFiles(VISIBLE);
            if (kids == null) continue;
            Arrays.sort(kids, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            String dirPath = display(dir);
            for (File k : kids) {
                if (++visited > SEARCH_MAX_VISITED || System.currentTimeMillis() > deadline) {
                    truncated = true;
                    break walk;
                }
                boolean isDir = k.isDirectory();
                if (k.getName().toLowerCase(Locale.ROOT).contains(needle)) {
                    if (found >= SEARCH_MAX_RESULTS) {
                        truncated = true;
                        break walk;
                    }
                    if (found++ > 0) sb.append(',');
                    sb.append("{\"name\":").append(q(k.getName()));
                    sb.append(",\"dir\":").append(isDir);
                    sb.append(",\"size\":").append(isDir ? 0 : k.length());
                    sb.append(",\"mtime\":").append(k.lastModified());
                    sb.append(",\"dirPath\":").append(q(dirPath)).append('}');
                }
                if (isDir) {
                    // Do not follow symlinks (cycles, escaping the root): a real child's canonical path equals dir + name.
                    try {
                        if (k.getCanonicalPath().equals(k.getAbsolutePath())) queue.add(k);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        String out = "{\"query\":" + q(q.trim()) + ",\"base\":" + q(display(base))
                + ",\"truncated\":" + truncated + ",\"results\":[" + sb + "]}";
        res.json(200, out);
    }

    // ----------------------------------------------------------------- misc

    private static final Map<String, String> MIME = new HashMap<>();

    static {
        String[][] t = {
                {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"}, {"png", "image/png"}, {"gif", "image/gif"},
                {"webp", "image/webp"}, {"heic", "image/heic"}, {"bmp", "image/bmp"}, {"svg", "image/svg+xml"},
                {"mp4", "video/mp4"}, {"m4v", "video/mp4"}, {"mkv", "video/x-matroska"}, {"webm", "video/webm"},
                {"mov", "video/quicktime"}, {"3gp", "video/3gpp"},
                {"mp3", "audio/mpeg"}, {"m4a", "audio/mp4"}, {"aac", "audio/aac"}, {"wav", "audio/wav"},
                {"flac", "audio/flac"}, {"ogg", "audio/ogg"}, {"opus", "audio/ogg"},
                {"pdf", "application/pdf"}, {"txt", "text/plain; charset=utf-8"}, {"log", "text/plain; charset=utf-8"},
                {"json", "application/json"}, {"zip", "application/zip"}, {"apk", "application/vnd.android.package-archive"},
                {"csv", "text/csv; charset=utf-8"}, {"md", "text/plain; charset=utf-8"}, {"xml", "text/plain; charset=utf-8"}, {"html", "text/plain; charset=utf-8"}, {"htm", "text/plain; charset=utf-8"}
        };
        for (String[] e : t) MIME.put(e[0], e[1]);
    }

    private static String mime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String m = MIME.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (m != null) return m;
        }
        String g = URLConnection.guessContentTypeFromName(name);
        return g != null ? g : "application/octet-stream";
    }

    private static String disposition(String name, boolean inline) {
        StringBuilder ascii = new StringBuilder();
        for (char c : name.toCharArray()) {
            ascii.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' && c != '%' ? c : '_');
        }
        StringBuilder enc = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int v = b & 0xff;
            boolean safe = (v >= 'a' && v <= 'z') || (v >= 'A' && v <= 'Z') || (v >= '0' && v <= '9')
                    || v == '.' || v == '-' || v == '_';
            if (safe) enc.append((char) v);
            else enc.append('%').append(String.format("%02X", v));
        }
        return (inline ? "inline" : "attachment") + "; filename=\"" + ascii + "\"; filename*=UTF-8''" + enc;
    }

    static String q(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static final String APPROVAL_PAGE = "<!doctype html><html lang=\"zh-Hant\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>等待手機核准</title>"
            + "<style>body{font:16px/1.7 system-ui,'Noto Sans TC','Microsoft JhengHei',sans-serif;max-width:30rem;margin:12vh auto;padding:0 1.25rem;color:#1b2220}"
            + "@media(prefers-color-scheme:dark){body{background:#121715;color:#e7ece9}}</style></head>"
            + "<body><h1>等待手機核准</h1><p>請在手機上的 LANFS App 核准這台裝置的連線。</p>"
            + "<p id=\"state\">等待核准中…</p><script>setInterval(function(){fetch('/api/approval/status',{credentials:'same-origin'}).then(function(r){return r.json()}).then(function(s){"
            + "if(s.status==='approved'){document.getElementById('state').textContent='已核准，正在連線…';location.reload()}"
            + "else if(s.status==='rejected'){document.getElementById('state').textContent='手機端已拒絕連線。'}}).catch(function(){})},1500)</script></body></html>";
}
