// SPDX-License-Identifier: AGPL-3.0-only
package io.github.azistvan17.scanruler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.net.ssl.SSLServerSocketFactory;

/**
 * ScanRuler's MCP server, on the phone itself: what scanruler-mcp does on a
 * computer, in the shell, so a model running on the same phone (NodeLLM,
 * say) can drive the ScanRuler beside it with nothing leaving the device.
 *
 * Two loopback listeners, both 127.0.0.1 only:
 *
 * - {@link #PAGE_PORT}, plain HTTP/WebSocket, is the page's end, exactly as
 *   scanruler-mcp serves it: GET /scanruler-mcp answers the hello fetch,
 *   and the page's WebSocket presents the pairing token and its commands
 *   and runs what it is sent (src/commands/bridge.ts, framing.ts).
 * - {@link #MCP_PORT}, HTTPS, is the model's end: MCP over Streamable HTTP
 *   (POST /mcp), stateless. HTTPS with a self-signed certificate made on
 *   the phone, because an Android MCP client may refuse cleartext even to
 *   loopback; the client pins the certificate by the fingerprint Settings
 *   shows, and presents the same pairing token as its access token.
 *
 * The tool list is the compact one a small local model can carry — the
 * server's own status/tools/batch, and the commands that return a picture
 * — as scanruler-mcp's --tools compact lists them; every other command is
 * read through scanruler_tools and run through scanruler_batch, and a call
 * by a command's own tool name works whether it was listed or not.
 *
 * Files: a command that takes a file's bytes takes a `path` on the phone
 * instead, read here and streamed to the page; a command that hands a file
 * back has it written into the app's export folder and answers with where.
 * A picture comes back as an MCP image as well.
 *
 * No dependencies: the WebSocket and HTTP handling is the few hundred lines
 * below, and the JSON is Json.java. Android specifics — the token, the
 * certificate, where exports land — are the caller's (MainActivity).
 */
final class LocalMcpServer {

    static final int PAGE_PORT = 7317;
    static final int MCP_PORT = 7318;
    /** What the page is told in its welcome; at least bridge.ts's
     *  WANTS_SERVER, or the page calls this connector out of date. */
    static final String VERSION = "0.4.0-android";
    private static final String PROTOCOL = "2025-06-18";
    private static final long CALL_TIMEOUT_MS = 300_000;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    private static final long MAX_FRAME_BYTES = 1024L * 1024 * 1024;

    private final String token;
    private final File exportDir;
    private final Consumer<String> log;
    private final SSLServerSocketFactory tls;
    private final ExecutorService threads = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "scanruler-local-mcp");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ServerSocket pageListener;
    private volatile ServerSocket mcpListener;
    private volatile Page page;

    LocalMcpServer(String token, File exportDir, Consumer<String> log, SSLServerSocketFactory tls) {
        this.token = token;
        this.exportDir = exportDir;
        this.log = log;
        this.tls = tls;
    }

    void start() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        pageListener = new ServerSocket(PAGE_PORT, 8, loopback);
        try {
            mcpListener = tls != null
                    ? tls.createServerSocket(MCP_PORT, 8, loopback)
                    : new ServerSocket(MCP_PORT, 8, loopback);
        } catch (IOException e) {
            pageListener.close();
            throw e;
        }
        threads.execute(() -> acceptLoop(pageListener, this::servePageSide));
        threads.execute(() -> acceptLoop(mcpListener, this::serveMcpSide));
        log.accept("on-phone MCP listening: page ws://127.0.0.1:" + PAGE_PORT
                + ", model https://127.0.0.1:" + MCP_PORT + "/mcp");
    }

    void stop() {
        closeQuietly(pageListener);
        closeQuietly(mcpListener);
        Page current = page;
        if (current != null) {
            current.close();
        }
        threads.shutdownNow();
    }

    boolean pageConnected() {
        Page current = page;
        return current != null && current.open;
    }

    private interface Handler {
        void serve(Socket socket) throws Exception;
    }

    private void acceptLoop(ServerSocket listener, Handler handler) {
        while (!listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                threads.execute(() -> {
                    try {
                        handler.serve(socket);
                    } catch (Exception e) {
                        log.accept("local MCP connection ended: "
                                + e.getClass().getSimpleName() + ": " + e.getMessage());
                    } finally {
                        closeQuietly(socket);
                    }
                });
            } catch (IOException e) {
                if (!listener.isClosed()) {
                    log.accept("local MCP accept failed: " + e.getMessage());
                }
                return;
            }
        }
    }

    // ---- the page's end: hello fetch and the command WebSocket ----

    private void servePageSide(Socket socket) throws Exception {
        // No read timeout: the page's socket idles between commands, and
        // a dead one is noticed when a call's answer never comes.
        socket.setSoTimeout(0);
        servePageSide(socket.getInputStream(), socket.getOutputStream(), () -> closeQuietly(socket));
    }

    /** The page's end over any streams — the socket above, or a test's pipes. */
    void servePageSide(InputStream in, OutputStream out, Runnable close) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        String request = readHeaders(in, headers);
        if (request == null) {
            return;
        }
        String[] parts = request.split(" ");
        String method = parts.length > 0 ? parts[0] : "";
        String path = parts.length > 1 ? parts[1] : "/";
        if ("GET".equals(method) && path.startsWith("/scanruler-mcp")) {
            // The fetch bridge.ts makes before the socket, from the page's
            // https://scanruler.local origin: it must be readable there.
            writeHttp(out, 200, "application/json",
                    Json.write(Json.map("server", "scanruler-mcp", "version", VERSION)),
                    "Access-Control-Allow-Origin: *\r\n");
            return;
        }
        if (!"websocket".equalsIgnoreCase(headers.getOrDefault("upgrade", ""))) {
            writeHttp(out, 404, "text/plain",
                    "scanruler-mcp (on-phone): waiting for the ScanRuler page. "
                            + "Switch on \"Local agent connection\" in ScanRuler's Settings.\n",
                    "Access-Control-Allow-Origin: *\r\n");
            return;
        }
        String origin = headers.get("origin");
        if (origin != null && !origin.equals("https://scanruler.local")
                && !origin.startsWith("http://127.0.0.1") && !origin.startsWith("http://localhost")) {
            writeHttp(out, 403, "text/plain", "Origin not allowed\n", "");
            return;
        }
        String key = headers.get("sec-websocket-key");
        if (key == null) {
            writeHttp(out, 400, "text/plain", "No Sec-WebSocket-Key\n", "");
            return;
        }
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        Page candidate = new Page(close, in, out);
        candidate.run();
    }

    /** One connected page: its hello, its commands, and the calls waiting
     *  on it, by id — link.js's Asker, in this shell. */
    private final class Page {
        private final Runnable close;
        private final InputStream in;
        private final OutputStream out;
        private final Object sendLock = new Object();
        private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
        private final AtomicLong nextId = new AtomicLong(1);
        volatile boolean open = true;
        volatile Map<String, Object> hello;
        volatile List<Object> commands = new ArrayList<>();

        Page(Runnable close, InputStream in, OutputStream out) {
            this.close = close;
            this.in = in;
            this.out = out;
        }

        void run() throws Exception {
            Map<String, Object> waitingBinary = null;
            ByteArrayOutputStream fragments = null;
            boolean fragmentBinary = false;
            for (;;) {
                Frame frame = readFrame(in);
                if (frame == null) {
                    break;
                }
                switch (frame.opcode) {
                    case 0x8: // close
                        sendFrame(0x8, frame.payload);
                        open = false;
                        break;
                    case 0x9: // ping
                        sendFrame(0xA, frame.payload);
                        continue;
                    case 0xA: // pong
                        continue;
                    case 0x0: // continuation
                        if (fragments != null) {
                            fragments.write(frame.payload);
                            if (frame.fin) {
                                byte[] whole = fragments.toByteArray();
                                fragments = null;
                                waitingBinary = deliver(whole, fragmentBinary, waitingBinary);
                            }
                        }
                        continue;
                    case 0x1:
                    case 0x2:
                        if (!frame.fin) {
                            fragments = new ByteArrayOutputStream();
                            fragments.write(frame.payload);
                            fragmentBinary = frame.opcode == 0x2;
                            continue;
                        }
                        waitingBinary = deliver(frame.payload, frame.opcode == 0x2, waitingBinary);
                        continue;
                    default:
                        continue;
                }
                break;
            }
            open = false;
            if (page == this) {
                page = null;
            }
            for (Pending pendingCall : pending.values()) {
                pendingCall.fail("unavailable",
                        "The ScanRuler page closed the connection before it answered. "
                                + "If it was a change, it may still have been made: read session_state before running it again.");
            }
            pending.clear();
        }

        /** A whole message, or the bytes one announced (framing.ts). Returns
         *  the message still waiting for its bytes, or null. */
        private Map<String, Object> deliver(byte[] payload, boolean binary,
                                            Map<String, Object> waitingBinary) throws Exception {
            if (binary) {
                if (waitingBinary == null) {
                    throw new IOException("bytes arrived that no message announced");
                }
                String path = Json.string(waitingBinary.remove("binary"));
                setPath(waitingBinary, path, payload);
                receive(waitingBinary);
                return null;
            }
            if (waitingBinary != null) {
                throw new IOException("expected the bytes a message announced, got text");
            }
            Map<String, Object> message = Json.object(Json.parse(new String(payload, StandardCharsets.UTF_8)));
            if (message == null) {
                throw new IOException("a message must be a JSON object");
            }
            if (message.get("binary") instanceof String) {
                return message;
            }
            receive(message);
            return null;
        }

        private void receive(Map<String, Object> message) throws Exception {
            if (hello == null) {
                greet(message);
                return;
            }
            if ("visibility".equals(message.get("event"))) {
                hello.put("hidden", Boolean.TRUE.equals(message.get("hidden")));
                return;
            }
            if ("commands".equals(message.get("event")) && message.get("commands") instanceof List) {
                commands = Json.array(message.get("commands"));
                return;
            }
            if ("progress".equals(message.get("event"))) {
                return; // The model hears the answer, not the running commentary.
            }
            Object id = message.get("id");
            if (id instanceof Number) {
                Pending pendingCall = pending.remove(((Number) id).longValue());
                if (pendingCall != null) {
                    if (message.get("error") != null) {
                        Map<String, Object> error = Json.object(message.get("error"));
                        pendingCall.fail(error == null ? "failed" : String.valueOf(error.getOrDefault("code", "failed")),
                                error == null ? String.valueOf(message.get("error"))
                                        : String.valueOf(error.getOrDefault("message", "the page refused")));
                    } else {
                        pendingCall.succeed(message.get("result"));
                    }
                }
            }
        }

        private void greet(Map<String, Object> message) throws Exception {
            Map<String, Object> said = Json.object(message.get("hello"));
            if (said == null) {
                refuse(4008, "The page did not say hello.");
                return;
            }
            if (!token.equals(said.get("token"))) {
                refuse(4001, "The pairing token does not match — in ScanRuler's Settings, "
                        + "use the on-phone MCP pairing shown there.");
                return;
            }
            Page existing = page;
            if (existing != null && existing != this && existing.open) {
                refuse(4009, "Another ScanRuler page is connected already.");
                return;
            }
            said.remove("token");
            hello = said;
            List<Object> offered = Json.array(said.get("commands"));
            commands = offered == null ? new ArrayList<>() : offered;
            page = this;
            send(Json.map("welcome", Json.map("server", "scanruler-mcp", "version", VERSION)), null);
            log.accept("ScanRuler page connected to on-phone MCP, with " + commands.size() + " commands");
        }

        private void refuse(int code, String reason) throws Exception {
            send(Json.map("refused", reason), null);
            byte[] payload = new byte[2 + Math.min(reason.length(), 100)];
            payload[0] = (byte) (code >> 8);
            payload[1] = (byte) code;
            System.arraycopy(reason.getBytes(StandardCharsets.UTF_8), 0, payload, 2, payload.length - 2);
            sendFrame(0x8, payload);
            open = false;
            close.run();
        }

        /** Run one command on the page and wait for its answer. `binaryPath`
         *  names where a file's bytes sit in the message, if they do. */
        Object run(String name, Map<String, Object> input, String binaryPath) throws Exception {
            long id = nextId.getAndIncrement();
            Pending pendingCall = new Pending();
            pending.put(id, pendingCall);
            Map<String, Object> message = Json.map("id", id, "method", "run", "name", name, "input", input);
            try {
                send(message, binaryPath);
            } catch (Exception e) {
                pending.remove(id);
                throw e;
            }
            return pendingCall.await(CALL_TIMEOUT_MS);
        }

        void send(Map<String, Object> message, String binaryPath) throws Exception {
            byte[] bytes = null;
            if (binaryPath != null) {
                Object found = getPath(message, binaryPath);
                if (!(found instanceof byte[])) {
                    throw new IllegalArgumentException("no bytes at " + binaryPath);
                }
                bytes = (byte[]) found;
                setPath(message, binaryPath, Json.map("size", (long) bytes.length));
                message.put("binary", binaryPath);
            }
            sendFrame(0x1, Json.write(message).getBytes(StandardCharsets.UTF_8));
            if (bytes != null) {
                sendFrame(0x2, bytes);
            }
        }

        void sendFrame(int opcode, byte[] payload) throws IOException {
            synchronized (sendLock) {
                ByteArrayOutputStream frame = new ByteArrayOutputStream();
                frame.write(0x80 | opcode);
                if (payload.length < 126) {
                    frame.write(payload.length);
                } else if (payload.length <= 0xffff) {
                    frame.write(126);
                    frame.write(payload.length >> 8);
                    frame.write(payload.length);
                } else {
                    frame.write(127);
                    long length = payload.length;
                    for (int i = 7; i >= 0; i--) {
                        frame.write((int) (length >> (8 * i)));
                    }
                }
                frame.write(payload);
                out.write(frame.toByteArray());
                out.flush();
            }
        }

        void close() {
            open = false;
            close.run();
        }
    }

    private static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        int second = in.read();
        if (second < 0) {
            return null;
        }
        boolean fin = (first & 0x80) != 0;
        int opcode = first & 0x0f;
        boolean masked = (second & 0x80) != 0;
        long length = second & 0x7f;
        if (length == 126) {
            length = (readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | readByte(in);
            }
        }
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw new IOException("frame too large: " + length);
        }
        byte[] mask = masked ? readFully(in, 4) : null;
        byte[] payload = readFully(in, (int) length);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }
        }
        return new Frame(fin, opcode, payload);
    }

    private static final class Pending {
        private Object result;
        private String[] error;
        private boolean done;

        synchronized void succeed(Object value) {
            result = value;
            done = true;
            notifyAll();
        }

        synchronized void fail(String code, String message) {
            error = new String[]{code, message};
            done = true;
            notifyAll();
        }

        synchronized Object await(long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!done) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    throw new ToolError("timeout",
                            "The ScanRuler page did not answer within " + (timeoutMs / 1000) + " s.");
                }
                wait(left);
            }
            if (error != null) {
                throw new ToolError(error[0], error[1]);
            }
            return result;
        }
    }

    private static final class ToolError extends Exception {
        private static final long serialVersionUID = 1L;
        final String code;

        ToolError(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    // ---- the model's end: MCP over Streamable HTTP, stateless ----

    private void serveMcpSide(Socket socket) throws Exception {
        socket.setSoTimeout(60_000);
        serveMcpSide(socket.getInputStream(), socket.getOutputStream());
    }

    /** The model's end over any streams — the socket above, or a test's pipes. */
    void serveMcpSide(InputStream in, OutputStream out) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        String request = readHeaders(in, headers);
        if (request == null) {
            return;
        }
        String[] parts = request.split(" ");
        String method = parts.length > 0 ? parts[0] : "";
        String path = parts.length > 1 ? parts[1] : "/";
        if (!path.equals("/mcp") && !path.startsWith("/mcp?")) {
            writeHttp(out, 404, "text/plain", "The MCP endpoint is /mcp.\n", "");
            return;
        }
        int length = 0;
        try {
            length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        } catch (NumberFormatException ignored) {
            // Answered as an empty body below.
        }
        if (length < 0 || length > MAX_BODY_BYTES) {
            writeHttp(out, 413, "text/plain", "Request too large.\n", "");
            return;
        }
        // The body is read before any refusal: closing with it unread
        // resets the connection, and the client sees a broken pipe where
        // the refusal should be.
        String body = new String(readFully(in, length), StandardCharsets.UTF_8);
        if (!authorized(headers)) {
            writeHttp(out, 401, "application/json",
                    Json.write(Json.map("error", "the access token does not match")),
                    "WWW-Authenticate: Bearer\r\n");
            return;
        }
        if (!"POST".equals(method)) {
            // Stateless: no server-initiated stream, no session to end.
            writeHttp(out, 405, "text/plain", "Stateless MCP: POST only.\n", "Allow: POST\r\n");
            return;
        }
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (IllegalArgumentException e) {
            writeHttp(out, 400, "application/json", Json.write(rpcError(null, -32700, "Parse error")), "");
            return;
        }
        List<Object> requests = Json.array(parsed);
        if (requests == null) {
            requests = new ArrayList<>();
            requests.add(parsed);
        }
        List<Object> answers = new ArrayList<>();
        boolean initialize = false;
        for (Object one : requests) {
            Map<String, Object> rpc = Json.object(one);
            if (rpc == null) {
                answers.add(rpcError(null, -32600, "Invalid Request"));
                continue;
            }
            if ("initialize".equals(rpc.get("method"))) {
                initialize = true;
            }
            Object answer = handleRpc(rpc);
            if (answer != null) {
                answers.add(answer);
            }
        }
        if (answers.isEmpty()) {
            writeHttp(out, 202, "text/plain", "", "");
            return;
        }
        Object payload = Json.array(parsed) != null ? answers : answers.get(0);
        writeHttp(out, 200, "application/json", Json.write(payload),
                initialize ? "Mcp-Session-Id: scanruler-on-phone\r\n" : "");
    }

    private boolean authorized(Map<String, String> headers) {
        String authorization = headers.getOrDefault("authorization", "");
        if (authorization.equals("Bearer " + token) || authorization.equals(token)) {
            return true;
        }
        return token.equals(headers.get("x-api-key"));
    }

    private Object handleRpc(Map<String, Object> rpc) {
        Object id = rpc.get("id");
        String method = Json.string(rpc.get("method"));
        Map<String, Object> params = Json.object(rpc.get("params"));
        if (params == null) {
            params = new LinkedHashMap<>();
        }
        if (method == null) {
            return id == null ? null : rpcError(id, -32600, "Invalid Request");
        }
        switch (method) {
            case "initialize": {
                String asked = Json.string(params.get("protocolVersion"));
                String protocol = asked != null && asked.startsWith("202") ? asked : PROTOCOL;
                return rpcResult(id, Json.map(
                        "protocolVersion", protocol,
                        "capabilities", Json.map("tools", Json.map()),
                        "serverInfo", Json.map("name", "scanruler", "version", VERSION),
                        "instructions", "ScanRuler on this phone, measuring 3D scans. "
                                + "Call scanruler_status first; if no page is connected, the person must open "
                                + "ScanRuler and switch on Settings → Agents → Local agent connection. "
                                + "scanruler_tools lists every command; run them through scanruler_batch. "
                                + "Answers are in millimetres and degrees."));
            }
            case "notifications/initialized":
            case "notifications/cancelled":
                return null;
            case "ping":
                return rpcResult(id, Json.map());
            case "tools/list":
                return rpcResult(id, Json.map("tools", toolList()));
            case "tools/call":
                return rpcResult(id, callTool(Json.string(params.get("name")),
                        Json.object(params.get("arguments"))));
            case "resources/list":
                return rpcResult(id, Json.map("resources", new ArrayList<>()));
            case "resources/templates/list":
                return rpcResult(id, Json.map("resourceTemplates", new ArrayList<>()));
            case "prompts/list":
                return rpcResult(id, Json.map("prompts", new ArrayList<>()));
            default:
                return id == null ? null : rpcError(id, -32601, "Method not found: " + method);
        }
    }

    private static Map<String, Object> rpcResult(Object id, Object result) {
        return Json.map("jsonrpc", "2.0", "id", id, "result", result);
    }

    private static Map<String, Object> rpcError(Object id, int code, String message) {
        return Json.map("jsonrpc", "2.0", "id", id,
                "error", Json.map("code", (long) code, "message", message));
    }

    // ---- tools: the compact list, and running a command ----

    private List<Object> toolList() {
        List<Object> tools = new ArrayList<>();
        tools.add(Json.map(
                "name", "scanruler_status",
                "title", "ScanRuler status",
                "description", "Whether the ScanRuler page on this phone is connected, its version, "
                        + "and how many commands it offers. Call this first.",
                "inputSchema", Json.map("type", "object", "properties", Json.map(), "additionalProperties", false),
                "annotations", Json.map("readOnlyHint", true, "openWorldHint", false)));
        tools.add(Json.map(
                "name", "scanruler_tools",
                "title", "List ScanRuler commands",
                "description", "With no arguments, every command the page offers, a name and a line each. "
                        + "With `names` (tool names, dots as underscores), those commands' full definitions, "
                        + "up to 20 at a time. Run commands through scanruler_batch.",
                "inputSchema", Json.map("type", "object", "properties", Json.map(
                        "names", Json.map("type", "array", "items", Json.map("type", "string"),
                                "description", "Tool names to define in full.")),
                        "additionalProperties", false),
                "annotations", Json.map("readOnlyHint", true, "openWorldHint", false)));
        tools.add(Json.map(
                "name", "scanruler_batch",
                "title", "Run ScanRuler commands",
                "description", "Run commands in order, each answer in its place, stopped at the first refused "
                        + "unless continueOnError is true. One call is a batch of one. "
                        + "Example: {\"calls\":[{\"tool\":\"session_state\"}]}. "
                        + "A command that takes a file takes `path` on this phone instead of its bytes; "
                        + "a file a command hands back is written to the app's export folder and named in the answer.",
                "inputSchema", Json.map("type", "object", "properties", Json.map(
                        "calls", Json.map("type", "array", "items", Json.map("type", "object",
                                        "properties", Json.map(
                                                "tool", Json.map("type", "string"),
                                                "arguments", Json.map("type", "object")),
                                        "required", List.of("tool")),
                                "description", "The calls, in order."),
                        "continueOnError", Json.map("type", "boolean",
                                "description", "true: keep going past a refused call.")),
                        "required", List.of("calls"), "additionalProperties", false),
                "annotations", Json.map("readOnlyHint", false, "openWorldHint", false)));
        for (Object one : commands()) {
            Map<String, Object> command = Json.object(one);
            if (command != null && Boolean.TRUE.equals(command.get("returnsImage"))) {
                tools.add(toolFor(command));
            }
        }
        return tools;
    }

    private List<Object> commands() {
        Page current = page;
        return current == null ? new ArrayList<>() : current.commands;
    }

    private Map<String, Object> commandNamed(String toolName) {
        if (toolName == null) {
            return null;
        }
        for (Object one : commands()) {
            Map<String, Object> command = Json.object(one);
            if (command != null && toolName.equals(toolNameOf(command))) {
                return command;
            }
        }
        return null;
    }

    private static String toolNameOf(Map<String, Object> command) {
        return String.valueOf(command.get("name")).replace('.', '_');
    }

    /** A command as the tool a model sees: dots to underscores, and a file's
     *  bytes become a path on this phone (tools.js's toolFor, the part of it
     *  that fits in a shell). */
    private Map<String, Object> toolFor(Map<String, Object> command) {
        Map<String, Object> input = deepCopy(Json.object(command.get("input")));
        if (input == null) {
            input = Json.map("type", "object");
        }
        Map<String, Object> properties = Json.object(input.get("properties"));
        if (properties == null) {
            properties = new LinkedHashMap<>();
            input.put("properties", properties);
        }
        String bytesKey = bytesProperty(command);
        String description = String.valueOf(command.getOrDefault("description", ""));
        List<Object> required = Json.array(input.get("required"));
        if (required == null) {
            required = new ArrayList<>();
        }
        if (bytesKey != null) {
            properties.remove(bytesKey);
            properties.put("path", Json.map("type", "string", "minLength", 1L,
                    "description", "The file to read, by its path on this phone."));
            required.remove(bytesKey);
            required.remove("name");
            if (!required.contains("path")) {
                required.add(0, "path");
            }
            description += " The file is read from `path` on this phone.";
        }
        if (Boolean.TRUE.equals(command.get("returnsFile")) && !Boolean.TRUE.equals(command.get("returnsImage"))) {
            description += " The file is written to the app's export folder; the answer says where.";
        }
        if (required.isEmpty()) {
            input.remove("required");
        } else {
            input.put("required", required);
        }
        return Json.map(
                "name", toolNameOf(command),
                "title", command.get("title"),
                "description", description,
                "inputSchema", input,
                "annotations", Json.map(
                        "readOnlyHint", Boolean.TRUE.equals(command.get("readOnly")),
                        "openWorldHint", false));
    }

    private static String bytesProperty(Map<String, Object> command) {
        Map<String, Object> input = Json.object(command.get("input"));
        Map<String, Object> properties = input == null ? null : Json.object(input.get("properties"));
        if (properties == null) {
            return null;
        }
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            Map<String, Object> property = Json.object(entry.getValue());
            if (property != null && "string".equals(property.get("type"))
                    && "binary".equals(property.get("format"))) {
                return entry.getKey();
            }
        }
        return null;
    }

    private Map<String, Object> callTool(String name, Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = new LinkedHashMap<>();
        }
        try {
            switch (name == null ? "" : name) {
                case "scanruler_status":
                    return textResult(status());
                case "scanruler_tools":
                    return textResult(listTools(arguments));
                case "scanruler_batch":
                    return textResult(batch(arguments));
                default: {
                    Map<String, Object> command = commandNamed(name);
                    if (command == null) {
                        throw new ToolError("unknown_command", pageConnected()
                                ? "No such tool: " + name + ". scanruler_tools lists them."
                                : "No ScanRuler page is connected. Open ScanRuler on this phone and switch on "
                                        + "Settings → Agents → Local agent connection, then refresh this server's tools.");
                    }
                    return commandResult(command, runCommand(command, arguments));
                }
            }
        } catch (ToolError e) {
            return errorResult(e.code + ": " + e.getMessage());
        } catch (Exception e) {
            return errorResult("failed: " + e.getMessage());
        }
    }

    private Map<String, Object> status() {
        Page current = page;
        Map<String, Object> status = Json.map(
                "connected", pageConnected(),
                "server", Json.map("name", "scanruler", "version", VERSION,
                        "pagePort", (long) PAGE_PORT, "mcpPort", (long) MCP_PORT),
                "commands", (long) commands().size());
        if (current != null && current.hello != null) {
            status.put("page", Json.map(
                    "version", current.hello.get("version"),
                    "hidden", Boolean.TRUE.equals(current.hello.get("hidden"))));
        } else {
            status.put("note", "Open ScanRuler on this phone and switch on "
                    + "Settings → Agents → Local agent connection (the on-phone pairing there fills in the token).");
        }
        return status;
    }

    private Object listTools(Map<String, Object> arguments) {
        List<Object> names = Json.array(arguments.get("names"));
        if (names == null || names.isEmpty()) {
            List<Object> listed = new ArrayList<>();
            for (Object one : commands()) {
                Map<String, Object> command = Json.object(one);
                if (command == null) {
                    continue;
                }
                String description = String.valueOf(command.getOrDefault("description", ""));
                int stop = description.indexOf(". ");
                listed.add(Json.map("name", toolNameOf(command),
                        "description", stop > 0 ? description.substring(0, stop + 1) : description));
            }
            return Json.map("tools", listed, "connected", pageConnected());
        }
        List<Object> defined = new ArrayList<>();
        List<Object> unknown = new ArrayList<>();
        for (Object one : names.subList(0, Math.min(names.size(), 20))) {
            Map<String, Object> command = commandNamed(Json.string(one));
            if (command == null) {
                unknown.add(one);
            } else {
                defined.add(toolFor(command));
            }
        }
        return Json.map("tools", defined, "unknown", unknown);
    }

    private Object batch(Map<String, Object> arguments) throws Exception {
        List<Object> calls = Json.array(arguments.get("calls"));
        if (calls == null) {
            throw new ToolError("invalid_input", "calls: a list of {tool, arguments} is needed.");
        }
        boolean keepGoing = Boolean.TRUE.equals(arguments.get("continueOnError"));
        List<Object> answers = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            Map<String, Object> call = Json.object(calls.get(i));
            String tool = call == null ? null : Json.string(call.get("tool"));
            Map<String, Object> args = call == null ? null : Json.object(call.get("arguments"));
            try {
                Map<String, Object> command = commandNamed(tool);
                if (command == null) {
                    throw new ToolError("unknown_command", "No such tool: " + tool);
                }
                Object result = runCommand(command, args == null ? new LinkedHashMap<>() : args);
                answers.add(Json.map("tool", tool, "result", fileAnswer(command, result)));
            } catch (ToolError e) {
                answers.add(Json.map("tool", tool,
                        "error", Json.map("code", e.code, "message", e.getMessage())));
                if (!keepGoing) {
                    return Json.map("answers", answers,
                            "failed", Json.map("index", (long) i, "tool", tool));
                }
            }
        }
        return Json.map("answers", answers);
    }

    /** Run one command on the page: a `path` argument becomes the file's
     *  bytes, streamed as a binary frame; the answer is the page's. */
    private Object runCommand(Map<String, Object> command, Map<String, Object> arguments) throws Exception {
        Page current = page;
        if (current == null || !current.open || current.hello == null) {
            throw new ToolError("unavailable",
                    "No ScanRuler page is connected. Open ScanRuler on this phone and switch on "
                            + "Settings → Agents → Local agent connection.");
        }
        Map<String, Object> input = new LinkedHashMap<>(arguments);
        input.remove("wait");
        input.remove("timings");
        String binaryPath = null;
        String bytesKey = bytesProperty(command);
        if (bytesKey != null) {
            Object path = input.remove("path");
            if (!(path instanceof String) || ((String) path).isEmpty()) {
                throw new ToolError("invalid_input", "path: the file to open, by its path on this phone, is needed.");
            }
            File file = new File((String) path);
            if (!file.isFile()) {
                throw new ToolError("not_found", "path: no file at " + path + " on this phone.");
            }
            input.put(bytesKey, Files.readAllBytes(file.toPath()));
            if (input.get("name") == null) {
                input.put("name", file.getName());
            }
            binaryPath = "input." + bytesKey;
        }
        return current.run(String.valueOf(command.get("name")), input, binaryPath);
    }

    /** A command's answer as MCP content: a picture shown, a file written
     *  to the export folder and named, the rest as JSON text. */
    private Map<String, Object> commandResult(Map<String, Object> command, Object result) throws Exception {
        List<Object> content = new ArrayList<>();
        Object answered = fileAnswer(command, result, content);
        content.add(0, Json.map("type", "text", "text", Json.write(answered)));
        return Json.map("content", content, "isError", false);
    }

    private Object fileAnswer(Map<String, Object> command, Object result) throws Exception {
        return fileAnswer(command, result, null);
    }

    private Object fileAnswer(Map<String, Object> command, Object result, List<Object> content) throws Exception {
        Map<String, Object> answer = Json.object(result);
        Map<String, Object> file = answer == null ? null : Json.object(answer.get("file"));
        if (file == null || !(file.get("bytes") instanceof byte[])) {
            return result;
        }
        byte[] bytes = (byte[]) file.get("bytes");
        String name = String.valueOf(file.getOrDefault("name", "scanruler-export"));
        String mimeType = String.valueOf(file.getOrDefault("mimeType", "application/octet-stream"));
        Map<String, Object> copy = new LinkedHashMap<>(answer);
        if (Boolean.TRUE.equals(command.get("returnsImage")) && content != null) {
            content.add(Json.map("type", "image",
                    "data", Base64.getEncoder().encodeToString(bytes),
                    "mimeType", mimeType));
            copy.put("file", Json.map("name", name, "mimeType", mimeType, "size", (long) bytes.length));
            return copy;
        }
        File written = writeExport(name, bytes);
        copy.put("file", Json.map("name", name, "mimeType", mimeType,
                "size", (long) bytes.length, "path", written.getAbsolutePath()));
        return copy;
    }

    private File writeExport(String name, byte[] bytes) throws IOException {
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || safe.startsWith(".")) {
            safe = "scanruler-export" + safe;
        }
        if (!exportDir.exists() && !exportDir.mkdirs()) {
            throw new IOException("cannot make " + exportDir);
        }
        File file = new File(exportDir, safe);
        String stem = safe;
        String extension = "";
        int dot = safe.lastIndexOf('.');
        if (dot > 0) {
            stem = safe.substring(0, dot);
            extension = safe.substring(dot);
        }
        for (int n = 2; file.exists(); n++) {
            file = new File(exportDir, stem + "-" + n + extension);
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }

    private static Map<String, Object> textResult(Object value) {
        return Json.map("content", List.of(Json.map("type", "text", "text", Json.write(value))),
                "isError", false);
    }

    private static Map<String, Object> errorResult(String message) {
        return Json.map("content", List.of(Json.map("type", "text", "text", message)),
                "isError", true);
    }

    // ---- small shared pieces ----

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        return (Map<String, Object>) copyValue(map);
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), copyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(copyValue(item));
            }
            return copy;
        }
        return value;
    }

    private static Object getPath(Map<String, Object> map, String path) {
        Object at = map;
        for (String key : path.split("\\.")) {
            Map<String, Object> object = Json.object(at);
            if (object == null) {
                return null;
            }
            at = object.get(key);
        }
        return at;
    }

    private static void setPath(Map<String, Object> map, String path, Object value) {
        String[] keys = path.split("\\.");
        Map<String, Object> at = map;
        for (int i = 0; i < keys.length - 1; i++) {
            Map<String, Object> next = Json.object(at.get(keys[i]));
            if (next == null) {
                next = new LinkedHashMap<>();
                at.put(keys[i], next);
            }
            at = next;
        }
        at.put(keys[keys.length - 1], value);
    }

    /** Read an HTTP request head; returns the request line, fills headers
     *  (lower-cased names). Null when the peer said nothing. */
    private static String readHeaders(InputStream in, Map<String, String> headers) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            head.write(b);
            if (head.size() > MAX_HEADER_BYTES) {
                throw new IOException("request head too large");
            }
            // The blank line that ends the head: \r\n\r\n, or \n\n.
            // matched counts how much of "\r\n\r\n" the tail of the head is,
            // with a lone \n counting as the pair it stands in for.
            if (b == '\r') {
                matched = matched == 2 ? 3 : 1;
            } else if (b == '\n') {
                if (matched == 3 || matched == 4) {
                    break;
                }
                matched = matched == 1 ? 2 : 4;
            } else {
                matched = 0;
            }
        }
        if (head.size() == 0) {
            return null;
        }
        String[] lines = head.toString(StandardCharsets.UTF_8).split("\r?\n");
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        lines[i].substring(colon + 1).trim());
            }
        }
        return lines[0];
    }

    private static void writeHttp(OutputStream out, int status, String contentType,
                                  String body, String extraHeaders) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 202 ? "Accepted"
                : status == 400 ? "Bad Request" : status == 401 ? "Unauthorized"
                : status == 403 ? "Forbidden" : status == 404 ? "Not Found"
                : status == 405 ? "Method Not Allowed" : status == 413 ? "Payload Too Large" : "Error";
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + extraHeaders
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new IOException("connection closed mid-frame");
        }
        return b;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        int at = 0;
        while (at < length) {
            int read = in.read(bytes, at, length - at);
            if (read < 0) {
                throw new IOException("connection closed after " + at + " of " + length + " bytes");
            }
            at += read;
        }
        return bytes;
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // Closing anyway.
            }
        }
    }
}
