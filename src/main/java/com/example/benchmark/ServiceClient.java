package com.example.benchmark;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * HTTP/1.1 client for both standard benchmark requests (via JDK {@link HttpClient}) and
 * raw TCP socket requests for true TCP backpressure ({@code slow-reader}) and mid-stream disconnects
 * ({@code mid-stream-abort}).
 */
public final class ServiceClient {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final int STREAM_BUFFER_SIZE = 16 * 1024;

    private final URI baseUrl;
    private final String host;
    private final int port;
    private final HttpClient http;
    private final ObjectMapper mapper;

    public ServiceClient(URI baseUrl, ObjectMapper mapper) {
        this.baseUrl = baseUrl;
        this.host = baseUrl.getHost();
        this.port = baseUrl.getPort() > 0 ? baseUrl.getPort() : ("https".equalsIgnoreCase(baseUrl.getScheme()) ? 443 : 80);
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public record HttpResult(int status, long bytesRead) {
        public boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    public Map<String, Object> getJsonMap(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GET " + path + " returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return mapper.readValue(resp.body(), new TypeReference<>() {
        });
    }

    public JsonNode getJsonNode(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return null;
        }
        return mapper.readTree(resp.body());
    }

    public int createDocument(String title, String xmlPayload, String jsonPayload)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("xmlPayload", xmlPayload);
        body.put("jsonPayload", jsonPayload);
        byte[] encoded = mapper.writeValueAsBytes(body);
        HttpRequest req = HttpRequest.newBuilder(uri("/documents"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(encoded))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 201) {
            throw new IOException("POST /documents failed (" + resp.statusCode() + "): " + resp.body());
        }
        JsonNode node = mapper.readTree(resp.body());
        return node.get("id").asInt();
    }

    public void deleteDocument(int id) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri("/documents/" + id))
                .timeout(REQUEST_TIMEOUT)
                .DELETE()
                .build();
        http.send(req, HttpResponse.BodyHandlers.discarding());
    }

    /**
     * Streams an HTTP GET response into a small fixed buffer without allocating the full payload.
     */
    public HttpResult streamGet(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        long total = 0;
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        try (InputStream in = resp.body()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
            }
        }
        return new HttpResult(resp.statusCode(), total);
    }

    /**
     * Issues a streaming PUT with the given content type and payload bytes.
     */
    public HttpResult streamPut(String path, String contentType, byte[] payload)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
        return new HttpResult(resp.statusCode(), payload.length);
    }

    public HttpResult getJsonValue(int id, String jsonPath) throws IOException, InterruptedException {
        String encodedPath = URLEncoder.encode(jsonPath, StandardCharsets.UTF_8);
        return streamGet("/documents/" + id + "/json/value?path=" + encodedPath);
    }

    /**
     * Performs a raw HTTP/1.1 GET over a small-receive-buffer TCP socket while throttling reads to
     * {@code maxKbps} KiB/s so genuine TCP window backpressure reaches the server.
     */
    public HttpResult slowRawGet(String path, int maxKbps) throws IOException, InterruptedException {
        double bytesPerNano = (maxKbps * 1024.0) / 1_000_000_000.0;
        try (Socket socket = openRawSocket()) {
            sendGetRequest(socket.getOutputStream(), path);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
            RawHeaders headers = readHeaders(in);
            if (headers.status() < 200 || headers.status() >= 300) {
                return new HttpResult(headers.status(), 0);
            }
            long startNs = System.nanoTime();
            long bodyBytes = headers.chunked()
                    ? readChunkedBody(in, bytesPerNano, startNs, Long.MAX_VALUE)
                    : readFixedOrEofBody(in, headers.contentLength(), bytesPerNano, startNs, Long.MAX_VALUE);
            return new HttpResult(headers.status(), bodyBytes);
        }
    }

    /**
     * Performs a raw HTTP/1.1 GET, reads up to {@code abortAfterBytes} of the response body, and
     * immediately closes the socket to simulate a mid-stream client disconnect.
     */
    public HttpResult abortRawGet(String path, int abortAfterBytes) throws IOException, InterruptedException {
        try (Socket socket = openRawSocket()) {
            // Immediate RST on close if unread bytes remain, matching real client aborts.
            socket.setSoLinger(true, 0);
            sendGetRequest(socket.getOutputStream(), path);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
            RawHeaders headers = readHeaders(in);
            if (headers.status() < 200 || headers.status() >= 300) {
                return new HttpResult(headers.status(), 0);
            }
            long bodyBytes = headers.chunked()
                    ? readChunkedBody(in, 0.0, 0L, abortAfterBytes)
                    : readFixedOrEofBody(in, headers.contentLength(), 0.0, 0L, abortAfterBytes);
            return new HttpResult(headers.status(), bodyBytes);
        }
    }

    private Socket openRawSocket() throws IOException {
        if ("https".equalsIgnoreCase(baseUrl.getScheme())) {
            throw new UnsupportedOperationException("Raw socket slow-reader/abort currently supports http:// targets");
        }
        Socket socket = new Socket();
        socket.setReceiveBufferSize(16 * 1024);
        socket.setSoTimeout(60_000);
        socket.connect(new InetSocketAddress(host, port), 10_000);
        return socket;
    }

    private void sendGetRequest(OutputStream out, String path) throws IOException {
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private record RawHeaders(int status, long contentLength, boolean chunked) {
    }

    private static RawHeaders readHeaders(InputStream in) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null) {
            throw new IOException("EOF before HTTP status line");
        }
        String[] parts = statusLine.split(" ");
        if (parts.length < 2) {
            throw new IOException("Malformed HTTP status line: " + statusLine);
        }
        int status = Integer.parseInt(parts[1]);
        long contentLength = -1;
        boolean chunked = false;
        while (true) {
            String line = readLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase();
                String val = line.substring(colon + 1).trim().toLowerCase();
                if (name.equals("content-length")) {
                    contentLength = Long.parseLong(val);
                } else if (name.equals("transfer-encoding") && val.contains("chunked")) {
                    chunked = true;
                }
            }
        }
        return new RawHeaders(status, contentLength, chunked);
    }

    private static long readChunkedBody(
            InputStream in, double bytesPerNano, long startNs, long maxBytes)
            throws IOException, InterruptedException {
        long total = 0;
        byte[] buf = new byte[4096];
        while (total < maxBytes) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                break;
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) {
                continue;
            }
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                // Consume trailing CRLF (or trailers)
                readLine(in);
                break;
            }
            int remaining = chunkSize;
            while (remaining > 0 && total < maxBytes) {
                int toRead = (int) Math.min(buf.length, Math.min(remaining, maxBytes - total));
                int n = in.read(buf, 0, toRead);
                if (n < 0) {
                    return total;
                }
                remaining -= n;
                total += n;
                throttle(bytesPerNano, startNs, total);
            }
            if (total >= maxBytes) {
                return total;
            }
            // Consume chunk trailing CRLF
            readLine(in);
        }
        return total;
    }

    private static long readFixedOrEofBody(
            InputStream in, long contentLength, double bytesPerNano, long startNs, long maxBytes)
            throws IOException, InterruptedException {
        long total = 0;
        long limit = contentLength >= 0 ? Math.min(contentLength, maxBytes) : maxBytes;
        byte[] buf = new byte[4096];
        while (total < limit) {
            int toRead = (int) Math.min(buf.length, limit - total);
            int n = in.read(buf, 0, toRead);
            if (n < 0) {
                break;
            }
            total += n;
            throttle(bytesPerNano, startNs, total);
        }
        return total;
    }

    private static void throttle(double bytesPerNano, long startNs, long totalBytes)
            throws InterruptedException {
        if (bytesPerNano <= 0.0) {
            return;
        }
        long expectedNs = (long) (totalBytes / bytesPerNano);
        long sleepNs = expectedNs - (System.nanoTime() - startNs);
        if (sleepNs > 1_000_000L) {
            Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return sb.isEmpty() ? null : sb.toString();
            }
            if (b == '\n') {
                if (prev == '\r' && !sb.isEmpty()) {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) b);
            prev = b;
        }
    }

    private URI uri(String path) {
        return URI.create(baseUrl.toString() + path);
    }
}
