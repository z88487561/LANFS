package com.k.phonefileserver.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FileApiArchiveTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void archivesFoldersRecursivelyIncludingEmptyDirectories() throws Exception {
        File root = temporaryFolder.newFolder("root");
        File folder = new File(root, "photos");
        File nested = new File(folder, "nested");
        assertTrue(nested.mkdirs());
        write(new File(nested, "image one.jpg"), "image");
        assertTrue(new File(folder, "empty").mkdir());

        byte[] response = requestArchive(root, "/", Arrays.asList("/photos"));
        assertTrue(header(response).contains("Content-Disposition: attachment; filename=\"photos.zip\""));
        Map<String, String> entries = zipEntries(chunkBody(response));
        assertEquals("", entries.get("photos/"));
        assertEquals("", entries.get("photos/empty/"));
        assertEquals("image", entries.get("photos/nested/image one.jpg"));
    }

    @Test
    public void packagesMultipleSelectedFilesIntoOneArchive() throws Exception {
        File root = temporaryFolder.newFolder("root");
        write(new File(root, "a & b.txt"), "first");
        write(new File(root, "second.txt"), "second");

        byte[] response = requestArchive(root, "/", Arrays.asList("/a & b.txt", "/second.txt"));
        assertTrue(header(response).contains("Content-Disposition: attachment; filename=\"LANFS-download.zip\""));
        Map<String, String> entries = zipEntries(chunkBody(response));
        assertEquals("first", entries.get("a & b.txt"));
        assertEquals("second", entries.get("second.txt"));
    }

    @Test
    public void streamsArchivesLargerThanOneHttpChunk() throws Exception {
        File root = temporaryFolder.newFolder("root");
        byte[] content = new byte[64 * 1024];
        new Random(7).nextBytes(content);
        try (OutputStream out = new FileOutputStream(new File(root, "large.bin"))) {
            out.write(content);
        }

        byte[] response = requestArchive(root, "/", Arrays.asList("/large.bin", "/large.bin"));
        byte[] archive = chunkBody(response);
        assertTrue(archive.length > 8192);
        assertTrue(zipEntries(archive).containsKey("large.bin"));
    }

    @Test
    public void rejectsItemsOutsideTheSelectedBaseDirectory() throws Exception {
        File root = temporaryFolder.newFolder("root");
        assertTrue(new File(root, "inside").mkdir());
        write(new File(root, "outside.txt"), "outside");

        byte[] response = requestArchive(root, "/inside", Arrays.asList("/outside.txt"));
        assertTrue(header(response).startsWith("HTTP/1.1 400 Bad Request"));
        assertTrue(new String(response, StandardCharsets.ISO_8859_1).contains("bad_path"));
    }

    private static byte[] requestArchive(File root, String base, List<String> paths) throws Exception {
        StringBuilder form = new StringBuilder("base=").append(encode(base));
        for (String path : paths) form.append("&path=").append(encode(path));
        byte[] requestBody = form.toString().getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new HashMap<>();
        headers.put("cookie", "pfs_t=test-token");
        headers.put("content-type", "application/x-www-form-urlencoded");
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        HttpServer.Request request = new HttpServer.Request(
                "POST", "/api/archive", new HashMap<String, String>(), headers,
                new ByteArrayInputStream(requestBody), requestBody.length, "127.0.0.1", response);
        HttpServer.Response result = new HttpServer.Response(response, false, true);
        FileApi api = new FileApi(root, "test-token", true, "test", path -> null, null, null);
        api.handle(request, result);
        return response.toByteArray();
    }

    private static String encode(String value) throws Exception {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static String header(byte[] response) {
        int end = indexOf(response, new byte[]{'\r', '\n', '\r', '\n'}, 0);
        return new String(response, 0, end, StandardCharsets.ISO_8859_1);
    }

    private static byte[] chunkBody(byte[] response) {
        int position = indexOf(response, new byte[]{'\r', '\n', '\r', '\n'}, 0) + 4;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            int lineEnd = indexOf(response, new byte[]{'\r', '\n'}, position);
            int size = Integer.parseInt(new String(response, position, lineEnd - position, StandardCharsets.US_ASCII), 16);
            position = lineEnd + 2;
            if (size == 0) break;
            body.write(response, position, size);
            position += size + 2;
        }
        return body.toByteArray();
    }

    private static int indexOf(byte[] bytes, byte[] needle, int start) {
        for (int i = start; i <= bytes.length - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (bytes[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        throw new AssertionError("sequence not found");
    }

    private static Map<String, String> zipEntries(byte[] archive) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream contents = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int n;
                while ((n = zip.read(buffer)) != -1) contents.write(buffer, 0, n);
                entries.put(entry.getName(), new String(contents.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    private static void write(File file, String text) throws Exception {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
