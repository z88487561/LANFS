package com.k.phonefileserver.server;

import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class HttpServerMetricsTest {

    @Test
    public void countsBytesSentAndReceivedOverHttpConnections() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        HttpServer server = new HttpServer(port, (request, response) ->
                response.text(200, "ok"));
        try {
            server.start();
            try (Socket client = new Socket("127.0.0.1", server.getListeningPort())) {
                client.setSoTimeout(2000);
                OutputStream out = client.getOutputStream();
                out.write(("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();

                ByteArrayOutputStream response = new ByteArrayOutputStream();
                InputStream in = client.getInputStream();
                byte[] buffer = new byte[1024];
                int n;
                while ((n = in.read(buffer)) != -1) response.write(buffer, 0, n);
                assertTrue(new String(response.toByteArray(), StandardCharsets.US_ASCII).endsWith("ok"));
            }

            assertTrue(server.getMetrics().getReceivedBytes() > 0);
            assertTrue(server.getMetrics().getSentBytes() > 0);
        } finally {
            server.stop();
        }
    }

    @Test
    public void countsDistinctClientAddressesInsteadOfConcurrentSockets() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        HttpServer server = new HttpServer(port, (request, response) ->
                response.text(200, "ok"));
        try {
            server.start();
            try (Socket first = new Socket("127.0.0.1", server.getListeningPort());
                 Socket second = new Socket("127.0.0.1", server.getListeningPort())) {
                long deadline = System.currentTimeMillis() + 2000;
                while (server.getMetrics().getConnectionCount() < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10);
                }

                assertTrue(server.getMetrics().getConnectionCount() >= 2);
                assertTrue(server.getMetrics().getClientCount() == 1);
            }
        } finally {
            server.stop();
        }
    }
}
