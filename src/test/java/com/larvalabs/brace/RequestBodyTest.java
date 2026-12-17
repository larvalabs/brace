package com.larvalabs.brace;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for the large non-multipart request body hang.
 *
 * <p>{@code BraceHandler.handle()} reads non-multipart bodies with the blocking
 * {@code Content.Source.asString}. When the body arrives in more than one chunk
 * that read parks the handler on a {@code demand()} until the next chunk shows
 * up. That only works if handlers run on real virtual threads — parking one
 * frees its carrier to read the next chunk. Before the fix, {@code Brace.start()}
 * passed {@code Runnable::run} to {@code setVirtualThreadsExecutor}, which made
 * Jetty believe virtual threads were enabled while running handlers inline on
 * the producer thread; a multi-chunk body read then deadlocked the producer
 * until the 30s idle timeout fired and the request failed with a 500.
 *
 * <p>The bug only manifests when the body genuinely arrives split across
 * separate network reads. A normal client over loopback hands the whole body to
 * the socket buffer at once, so the handler never has to park — which is why
 * this test writes the request body in two halves over a raw socket with a
 * deliberate gap between them. On the buggy code the second half is never read;
 * the 8s socket timeout here turns that 30s stall into a fast failure.
 */
class RequestBodyTest {

    static Brace app;
    static int port;

    // A second app with a very small upload limit for the 413 tests.
    static Brace limitedApp;
    static int limitedPort;
    static final int SMALL_LIMIT = 100; // bytes

    @BeforeAll
    static void startApp() throws Exception {
        app = Brace.app().port(0).banner(false);
        // Echo the received body straight back so the test can assert the
        // handler saw every byte, not just a 200 status.
        app.post("/echo", req -> Result.text(req.body()));
        // Prefixed echo for the H2 gating tests: distinguishes "handler ran with empty
        // body" from "no response body".
        app.get("/echo", req -> Result.text("got:" + req.body()));
        app.post("/upload", req -> {
            var f = req.file("f");
            return Result.text(f.filename() + ":" + new String(f.bytes(), StandardCharsets.UTF_8));
        });
        app.start();
        port = app.actualPort();

        limitedApp = Brace.app().port(0).banner(false).maxUploadSize(SMALL_LIMIT);
        limitedApp.post("/echo", req -> Result.text(req.body()));
        limitedApp.start();
        limitedPort = limitedApp.actualPort();
    }

    @AfterAll
    static void stopApp() throws Exception {
        app.stop();
        limitedApp.stop();
    }

    /**
     * POSTs a body of {@code size} bytes in two halves with a gap between them,
     * forcing the handler to park mid-read, and asserts it round-trips intact.
     */
    private void assertRoundTripsChunked(int size) throws Exception {
        byte[] body = buildBody(size);
        int firstHalf = size / 2;

        String headers = "POST /echo HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Content-Type: text/plain\r\n"
            + "Content-Length: " + size + "\r\n"
            + "Connection: close\r\n"
            + "\r\n";

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 8_000);
            socket.setSoTimeout(8_000); // bug stalls ~30s — fail fast instead

            long startNanos = System.nanoTime();
            OutputStream out = socket.getOutputStream();
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(body, 0, firstHalf);
            out.flush();
            // Gap: the handler does its first read, then parks demanding the rest.
            Thread.sleep(250);
            out.write(body, firstHalf, size - firstHalf);
            out.flush();

            String raw = readAll(socket.getInputStream());
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

            int headerEnd = raw.indexOf("\r\n\r\n");
            assertTrue(headerEnd >= 0, "no complete response received for " + size + "-byte body");
            int status = Integer.parseInt(raw.substring(9, 12));
            String responseBody = raw.substring(headerEnd + 4);

            assertEquals(200, status, size + "-byte chunked body should not 500");
            assertEquals(size, responseBody.length(), size + "-byte body should round-trip fully");
            assertEquals(new String(body, StandardCharsets.US_ASCII), responseBody,
                size + "-byte body should round-trip intact");
            assertTrue(elapsedMs < 5_000,
                size + "-byte body completed in " + elapsedMs + "ms (the bug stalls ~30s)");
        }
    }

    private static String readAll(InputStream in) throws Exception {
        var buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toString(StandardCharsets.ISO_8859_1);
    }

    /** A printable, non-repeating-enough pattern so truncation shows up as a mismatch. */
    private static byte[] buildBody(int size) {
        byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) ('!' + (i % 90));
        }
        return body;
    }

    @Test
    void smallBodyRoundTrips() throws Exception {
        assertRoundTripsChunked(1024); // straddles a read even when small
    }

    @Test
    void bodyAtChunkBoundaryRoundTrips() throws Exception {
        assertRoundTripsChunked(64 * 1024); // ~the empirical failure threshold
    }

    @Test
    void mediumBodyRoundTrips() throws Exception {
        assertRoundTripsChunked(256 * 1024);
    }

    @Test
    void largeBodyRoundTrips() throws Exception {
        assertRoundTripsChunked(1024 * 1024);
    }

    // --- H3: maxUploadSize enforcement on plain (non-multipart) bodies ---

    /**
     * Sends an HTTP/1.1 request to the limited app using a raw socket, returning the
     * status code parsed from the response line. Sends the body as a single chunk so
     * there is no ambiguity about delivery.
     */
    private int sendRawPost(int targetPort, String path, byte[] bodyBytes,
                            String contentLengthOverride) throws Exception {
        String clHeader = contentLengthOverride != null
            ? contentLengthOverride
            : String.valueOf(bodyBytes.length);
        String headers = "POST " + path + " HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Content-Type: text/plain\r\n"
            + "Content-Length: " + clHeader + "\r\n"
            + "Connection: close\r\n"
            + "\r\n";

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", targetPort), 8_000);
            socket.setSoTimeout(8_000);
            OutputStream out = socket.getOutputStream();
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
            String raw = readAll(socket.getInputStream());
            // HTTP/1.1 status line: "HTTP/1.1 NNN ..."
            return Integer.parseInt(raw.substring(9, 12));
        }
    }

    /**
     * Sends an HTTP/1.1 chunked-transfer-encoding request to bypass the
     * Content-Length fast-reject path and exercise the bounded-read accumulator.
     */
    private int sendChunkedPost(int targetPort, String path, byte[] bodyBytes) throws Exception {
        // Build the chunked body: one chunk carrying all the bytes, then a terminal chunk.
        String chunkSizeHex = Integer.toHexString(bodyBytes.length);
        byte[] chunkHeader = (chunkSizeHex + "\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] chunkTrailer = "\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

        String headers = "POST " + path + " HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Content-Type: text/plain\r\n"
            + "Transfer-Encoding: chunked\r\n"
            + "Connection: close\r\n"
            + "\r\n";

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", targetPort), 8_000);
            socket.setSoTimeout(8_000);
            OutputStream out = socket.getOutputStream();
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(chunkHeader);
            out.write(bodyBytes);
            out.write(chunkTrailer);
            out.flush();
            String raw = readAll(socket.getInputStream());
            return Integer.parseInt(raw.substring(9, 12));
        }
    }

    @Test
    void oversizedContentLengthRejectedWith413() throws Exception {
        // Body is SMALL_LIMIT+1 bytes; Content-Length tells the server the true size.
        // The fast-reject path should return 413 without reading the body.
        byte[] body = buildBody(SMALL_LIMIT + 1);
        int status = sendRawPost(limitedPort, "/echo", body, null);
        assertEquals(413, status, "Content-Length over limit should return 413");
    }

    @Test
    void oversizedChunkedBodyRejectedWith413() throws Exception {
        // Body is SMALL_LIMIT+1 bytes sent with Transfer-Encoding: chunked (no Content-Length).
        // The Content-Length fast-reject path is bypassed; the bounded-read accumulator must
        // catch the overflow.
        byte[] body = buildBody(SMALL_LIMIT + 1);
        int status = sendChunkedPost(limitedPort, "/echo", body);
        assertEquals(413, status, "Chunked body over limit should return 413");
    }

    @Test
    void bodyAtExactLimitSucceeds() throws Exception {
        // Body is exactly SMALL_LIMIT bytes — should be accepted (200).
        byte[] body = buildBody(SMALL_LIMIT);
        int status = sendRawPost(limitedPort, "/echo", body, null);
        assertEquals(200, status, "Body at exactly the limit should succeed");
    }

    // --- H2: the body read is skipped for requests that declare no body, but the
    // gating is on declared content (Content-Length/Transfer-Encoding), not method ---

    /** Sends a raw HTTP/1.1 request and returns the full response (headers + body). */
    private String sendRaw(int targetPort, String request) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", targetPort), 8_000);
            socket.setSoTimeout(8_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return readAll(socket.getInputStream());
        }
    }

    private static String responseBody(String raw) {
        int headerEnd = raw.indexOf("\r\n\r\n");
        assertTrue(headerEnd >= 0, "no complete response: " + raw);
        return raw.substring(headerEnd + 4);
    }

    @Test
    void postWithContentLengthZeroReachesHandlerWithEmptyBody() throws Exception {
        String raw = sendRaw(port, "POST /echo HTTP/1.1\r\n"
            + "Host: localhost\r\nContent-Type: text/plain\r\n"
            + "Content-Length: 0\r\nConnection: close\r\n\r\n");
        assertEquals(200, Integer.parseInt(raw.substring(9, 12)));
        assertEquals("", responseBody(raw), "explicit empty body should reach the handler as \"\"");
    }

    @Test
    void getWithoutBodyReachesHandlerWithEmptyBody() throws Exception {
        String raw = sendRaw(port, "GET /echo HTTP/1.1\r\n"
            + "Host: localhost\r\nConnection: close\r\n\r\n");
        assertEquals(200, Integer.parseInt(raw.substring(9, 12)));
        assertEquals("got:", responseBody(raw), "bodyless GET sees empty string, not null");
    }

    @Test
    void getWithDeclaredBodyIsStillRead() throws Exception {
        // The skip is keyed on declared content, not on the method: a GET that carries
        // Content-Length must still have its body read (unusual but legal clients exist).
        String raw = sendRaw(port, "GET /echo HTTP/1.1\r\n"
            + "Host: localhost\r\nContent-Type: text/plain\r\n"
            + "Content-Length: 5\r\nConnection: close\r\n\r\nhello");
        assertEquals(200, Integer.parseInt(raw.substring(9, 12)));
        assertEquals("got:hello", responseBody(raw), "GET with declared body must read it");
    }

    @Test
    void bodylessRequestsNeverReachTheBodyRead() throws Exception {
        // The behavior tests above pass whether or not the read is skipped (an empty read
        // yields "" too), which is how H2 was lost in merge b8609b6 unnoticed. Count reads.
        var reads = app.handler().plainBodyReads;

        long before = reads.sum();
        sendRaw(port, "GET /echo HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
        sendRaw(port, "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
            + "Content-Length: 0\r\nConnection: close\r\n\r\n");
        assertEquals(before, reads.sum(), "a request declaring no body must not allocate a read buffer");

        sendRaw(port, "GET /echo HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
            + "Content-Length: 5\r\nConnection: close\r\n\r\nhello");
        assertEquals(before + 1, reads.sum(), "a declared body is read exactly once");
    }

    @Test
    void chunkedBodyWithoutContentLengthIsRead() throws Exception {
        // Transfer-Encoding: chunked carries no Content-Length; it must still count as a body.
        String raw = sendRaw(port, "POST /echo HTTP/1.1\r\nHost: localhost\r\n"
            + "Content-Type: text/plain\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
        assertEquals(200, Integer.parseInt(raw.substring(9, 12)));
        assertEquals("hello world", responseBody(raw));
    }

    @Test
    void chunkedMultipartUploadIsParsed() throws Exception {
        // Multipart is parsed (and spilled) before the H2 gate; a chunked upload with no
        // Content-Length must still reach the handler with its file.
        String part = "--b0undary\r\n"
            + "Content-Disposition: form-data; name=\"f\"; filename=\"a.txt\"\r\n"
            + "Content-Type: text/plain\r\n\r\n"
            + "file-bytes\r\n"
            + "--b0undary--\r\n";
        String raw = sendRaw(port, "POST /upload HTTP/1.1\r\nHost: localhost\r\n"
            + "Content-Type: multipart/form-data; boundary=b0undary\r\n"
            + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            + Integer.toHexString(part.length()) + "\r\n" + part + "\r\n0\r\n\r\n");
        assertEquals(200, Integer.parseInt(raw.substring(9, 12)), raw);
        assertEquals("a.txt:file-bytes", responseBody(raw));
    }


    // --- A body the client breaks (bad chunking, or cut short) is a 400, not a 500 that records
    // an error: a scanner sending GET /page with a broken body filed a framework error per path ---

    @Test
    void malformedChunkedBodyIsBadRequest() throws Exception {
        int before = app.stats().recentErrors().size();
        String raw = sendRaw(port, "GET /echo HTTP/1.1\r\nHost: localhost\r\n"
            + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            + "zz\r\nhello\r\n0\r\n\r\n");
        assertEquals(400, Integer.parseInt(raw.substring(9, 12)), raw);
        assertEquals(before, app.stats().recentErrors().size(), "no error recorded");
    }

    @Test
    void bodyCutShortIsBadRequest() throws Exception {
        int before = app.stats().recentErrors().size();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 8_000);
            socket.setSoTimeout(8_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /echo HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
                + "Content-Length: 50\r\nConnection: close\r\n\r\nonly ten b").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.shutdownOutput(); // the client goes away before sending the declared 50 bytes
            String raw = readAll(socket.getInputStream());
            if (!raw.isEmpty()) {
                assertEquals(400, Integer.parseInt(raw.substring(9, 12)), raw);
            }
        }
        // Whether or not a response reached the client, no framework error was recorded.
        Thread.sleep(200);
        assertEquals(before, app.stats().recentErrors().size(), "no error recorded");
    }
}
