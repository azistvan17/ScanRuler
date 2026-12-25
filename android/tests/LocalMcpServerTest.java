// SPDX-License-Identifier: AGPL-3.0-only
package io.github.azistvan17.scanruler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * The on-phone MCP server on a desktop JDK: a fake page on the WebSocket
 * end (hello, commands, answers, a picture's bytes as a binary frame) and
 * MCP calls on the HTTP end, as a model app on the phone would make them.
 * Over pipes, not sockets: the protocol is what is tested here; the
 * listeners and the TLS factory are the shell's, untested by this.
 *
 * Run: javac -d /tmp/scanruler-test Json.java LocalMcpServer.java
 *      android/tests/LocalMcpServerTest.java && java -cp /tmp/scanruler-test
 *      io.github.azistvan17.scanruler.LocalMcpServerTest
 * (paths from the repository root, the two sources under android/app/…).
 */
public final class LocalMcpServerTest {

    private static int checks;
    private static LocalMcpServer server;

    public static void main(String[] args) throws Exception {
        File exports = Files.createTempDirectory("scanruler-mcp-test").toFile();
        server = new LocalMcpServer("test-token", exports,
                line -> System.out.println("  server: " + line), null);
        run(exports);
        System.out.println("LocalMcpServerTest: " + checks + " checks passed");
    }

    private static void run(File exports) throws Exception {
        // No token, no tools.
        check(mcp(null, rpc(1, "tools/list", Json.map())).status == 401, "unauthorized is 401");
        check(mcp("wrong", rpc(1, "tools/list", Json.map())).status == 401, "wrong token is 401");

        // Before the page connects: status says so, a command is refused.
        Map<String, Object> init = result(mcp("test-token", rpc(1, "initialize",
                Json.map("protocolVersion", "2025-06-18"))));
        check("2025-06-18".equals(init.get("protocolVersion")), "initialize protocol");
        check(mcp("test-token", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").status == 202,
                "notification is 202");
        Map<String, Object> status = toolText(mcp("test-token", call(2, "scanruler_status", Json.map())));
        check(Boolean.FALSE.equals(status.get("connected")), "status: not connected yet");

        FakePage page = new FakePage();
        page.hello("test-token");
        Map<String, Object> welcome = page.next();
        check(Json.object(welcome.get("welcome")) != null, "page welcomed");

        status = toolText(mcp("test-token", call(3, "scanruler_status", Json.map())));
        check(Boolean.TRUE.equals(status.get("connected")), "status: connected");
        check(((Number) status.get("commands")).longValue() == 3, "status: 3 commands");

        // The compact list: the server's three and the picture command.
        Map<String, Object> listed = result(mcp("test-token", rpc(4, "tools/list", Json.map())));
        List<Object> tools = Json.array(listed.get("tools"));
        check(tools.size() == 4, "compact list has 4 tools, got " + tools.size());
        check(tools.stream().anyMatch(t -> "view_render".equals(Json.object(t).get("name"))),
                "picture tool listed");
        check(tools.stream().noneMatch(t -> "session_state".equals(Json.object(t).get("name"))),
                "plain command not listed");

        // scanruler_tools: names first, then a definition — scan_open's
        // bytes have become a path.
        Map<String, Object> names = toolText(mcp("test-token", call(5, "scanruler_tools", Json.map())));
        check(Json.array(names.get("tools")).size() == 3, "tools: 3 named");
        Map<String, Object> defined = toolText(mcp("test-token",
                call(6, "scanruler_tools", Json.map("names", List.of("scan_open", "nope")))));
        Map<String, Object> scanOpen = Json.object(Json.array(defined.get("tools")).get(0));
        Map<String, Object> properties = Json.object(
                Json.object(scanOpen.get("inputSchema")).get("properties"));
        check(properties.containsKey("path") && !properties.containsKey("bytes"),
                "scan_open takes a path, not bytes");
        check(Json.array(defined.get("unknown")).size() == 1, "unknown named");

        // A batch: session_state answered by the fake page.
        Thread answerer = new Thread(() -> {
            try {
                Map<String, Object> run = page.next();
                check("session.state".equals(run.get("name")), "page asked session.state");
                page.send(Json.map("id", run.get("id"),
                        "result", Json.map("scan", Json.map("name", "part.stl"))), null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        answerer.start();
        Map<String, Object> batch = toolText(mcp("test-token", call(7, "scanruler_batch",
                Json.map("calls", List.of(Json.map("tool", "session_state"))))));
        answerer.join();
        Map<String, Object> answer = Json.object(Json.array(batch.get("answers")).get(0));
        check("part.stl".equals(Json.object(Json.object(answer.get("result")).get("scan")).get("name")),
                "batch answer came back");

        // scan_open by path: the file's bytes reach the page as a binary frame.
        File scan = new File(exports, "part.stl");
        Files.write(scan.toPath(), "solid part\nendsolid part\n".getBytes(StandardCharsets.UTF_8));
        Thread opener = new Thread(() -> {
            try {
                Map<String, Object> run = page.next();
                Map<String, Object> input = Json.object(run.get("input"));
                check(input.get("bytes") instanceof byte[], "page got the scan bytes");
                check(new String((byte[]) input.get("bytes"), StandardCharsets.UTF_8).startsWith("solid"),
                        "scan bytes are the file's");
                check("part.stl".equals(input.get("name")), "scan name from the path");
                page.send(Json.map("id", run.get("id"), "result", Json.map("name", "part.stl")), null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        opener.start();
        Map<String, Object> opened = toolText(mcp("test-token", call(8, "scanruler_batch",
                Json.map("calls", List.of(Json.map("tool", "scan_open",
                        "arguments", Json.map("path", scan.getAbsolutePath())))))));
        opener.join();
        check(Json.array(opened.get("answers")).size() == 1, "scan_open answered");

        // A missing path is refused before the page is asked.
        Map<String, Object> missing = toolText(mcp("test-token", call(9, "scanruler_batch",
                Json.map("calls", List.of(Json.map("tool", "scan_open",
                        "arguments", Json.map("path", "/no/such/part.stl")))))));
        Map<String, Object> failed = Json.object(Json.array(missing.get("answers")).get(0));
        check("not_found".equals(Json.object(failed.get("error")).get("code")), "missing path refused");

        // view_render directly: the picture comes back as MCP image content.
        Thread renderer = new Thread(() -> {
            try {
                Map<String, Object> run = page.next();
                check("view.render".equals(run.get("name")), "page asked view.render");
                Map<String, Object> result = Json.map(
                        "file", Json.map("name", "view.png", "mimeType", "image/png",
                                "bytes", new byte[]{1, 2, 3}),
                        "width", 10L);
                page.send(Json.map("id", run.get("id"), "result", result), "result.file.bytes");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        renderer.start();
        Map<String, Object> rendered = result(mcp("test-token", call(10, "view_render", Json.map())));
        renderer.join();
        List<Object> content = Json.array(rendered.get("content"));
        check(content.stream().anyMatch(c -> "image".equals(Json.object(c).get("type"))),
                "picture returned as image content");
        Map<String, Object> image = content.stream().map(Json::object)
                .filter(c -> "image".equals(c.get("type"))).findFirst().orElseThrow();
        check(Base64.getDecoder().decode((String) image.get("data")).length == 3, "image bytes intact");

        // A refused command is a tool error, not a crash.
        Thread refuser = new Thread(() -> {
            try {
                Map<String, Object> run = page.next();
                page.send(Json.map("id", run.get("id"),
                        "error", Json.map("code", "no_scan", "message", "no scan open")), null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        refuser.start();
        Map<String, Object> refused = result(mcp("test-token", call(11, "session_state", Json.map())));
        refuser.join();
        check(Boolean.TRUE.equals(refused.get("isError")), "refusal is a tool error");

        page.close();
    }

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok: " + what);
    }

    private static String rpc(long id, String method, Map<String, Object> params) {
        return Json.write(Json.map("jsonrpc", "2.0", "id", id, "method", method, "params", params));
    }

    private static String call(long id, String tool, Map<String, Object> arguments) {
        return rpc(id, "tools/call", Json.map("name", tool, "arguments", arguments));
    }

    private static final class Answer {
        final int status;
        final Map<String, Object> body;

        Answer(int status, Map<String, Object> body) {
            this.status = status;
            this.body = body;
        }
    }

    private static Answer mcp(String token, String body) throws Exception {
        Pipe toServerPipe = Pipe.open();
        InputStream serverIn = Channels.newInputStream(toServerPipe.source());
        OutputStream toServer = Channels.newOutputStream(toServerPipe.sink());
        Pipe fromServerPipe = Pipe.open();
        InputStream fromServer = Channels.newInputStream(fromServerPipe.source());
        OutputStream serverOut = Channels.newOutputStream(fromServerPipe.sink());
        Thread serving = new Thread(() -> {
            try {
                server.serveMcpSide(serverIn, serverOut);
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                try {
                    serverOut.close();
                } catch (Exception ignored) {
                    // Done answering.
                }
            }
        });
        serving.start();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                + (token == null ? "" : "Authorization: Bearer " + token + "\r\n")
                + "Content-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
        toServer.write(head.getBytes(StandardCharsets.UTF_8));
        toServer.write(bytes);
        toServer.flush();
        String all = new String(fromServer.readAllBytes(), StandardCharsets.UTF_8);
        serving.join();
        int status = Integer.parseInt(all.split(" ")[1]);
        String json = all.substring(all.indexOf("\r\n\r\n") + 4);
        return new Answer(status, json.isBlank() ? Json.map() : Json.object(Json.parse(json)));
    }

    private static Map<String, Object> result(Answer answer) {
        check(answer.status == 200, "HTTP 200, got " + answer.status);
        return Json.object(answer.body.get("result"));
    }

    private static Map<String, Object> toolText(Answer answer) {
        Map<String, Object> result = result(answer);
        List<Object> content = Json.array(result.get("content"));
        return Json.object(Json.parse((String) Json.object(content.get(0)).get("text")));
    }

    /** The page's end, as bridge.ts speaks it: masked frames, hello first,
     *  a file's bytes as the binary frame after the JSON that names them. */
    private static final class FakePage {
        private final InputStream in;
        private final OutputStream out;
        private final Thread serving;
        private Map<String, Object> waitingBinary;

        FakePage() throws Exception {
            Pipe toServerPipe = Pipe.open();
            InputStream serverIn = Channels.newInputStream(toServerPipe.source());
            out = Channels.newOutputStream(toServerPipe.sink());
            Pipe fromServerPipe = Pipe.open();
            in = Channels.newInputStream(fromServerPipe.source());
            OutputStream serverOut = Channels.newOutputStream(fromServerPipe.sink());
            serving = new Thread(() -> {
                try {
                    server.servePageSide(serverIn, serverOut, () -> {
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            serving.start();
            String key = Base64.getEncoder().encodeToString(new byte[16]);
            out.write(("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\nOrigin: https://scanruler.local\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            String head = readHead();
            check(head.contains("101"), "websocket upgrade accepted");
        }

        private String readHead() throws Exception {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            int b;
            while ((b = in.read()) >= 0) {
                head.write(b);
                matched = b == "\r\n\r\n".charAt(matched) ? matched + 1 : (b == '\r' ? 1 : 0);
                if (matched == 4) {
                    break;
                }
            }
            return head.toString(StandardCharsets.UTF_8);
        }

        void hello(String token) throws Exception {
            List<Object> commands = List.of(
                    Json.map("name", "session.state", "title", "Read the session",
                            "description", "The whole session as JSON.",
                            "input", Json.map("type", "object", "properties", Json.map()),
                            "readOnly", true, "returnsFile", false, "returnsImage", false),
                    Json.map("name", "scan.open", "title", "Open a scan",
                            "description", "Open a mesh as the scan.",
                            "input", Json.map("type", "object", "properties", Json.map(
                                    "bytes", Json.map("type", "string", "format", "binary"),
                                    "name", Json.map("type", "string")),
                                    "required", List.of("bytes", "name")),
                            "readOnly", false, "returnsFile", false, "returnsImage", false),
                    Json.map("name", "view.render", "title", "Render the view",
                            "description", "A picture of the view.",
                            "input", Json.map("type", "object", "properties", Json.map()),
                            "readOnly", true, "returnsFile", true, "returnsImage", true));
            send(Json.map("hello", Json.map("app", "ScanRuler", "version", "0.15.10",
                    "token", token, "commands", commands, "hidden", false)), null);
        }

        void send(Map<String, Object> message, String binaryPath) throws Exception {
            byte[] bytes = null;
            if (binaryPath != null) {
                String[] keys = binaryPath.split("\\.");
                Map<String, Object> at = message;
                for (int i = 0; i < keys.length - 1; i++) {
                    at = Json.object(at.get(keys[i]));
                }
                bytes = (byte[]) at.get(keys[keys.length - 1]);
                at.put(keys[keys.length - 1], Json.map("size", (long) bytes.length));
                message.put("binary", binaryPath);
            }
            frame(0x1, Json.write(message).getBytes(StandardCharsets.UTF_8));
            if (bytes != null) {
                frame(0x2, bytes);
            }
        }

        private void frame(int opcode, byte[] payload) throws Exception {
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x80 | opcode);
            byte[] mask = {1, 2, 3, 4};
            if (payload.length < 126) {
                frame.write(0x80 | payload.length);
            } else {
                frame.write(0x80 | 126);
                frame.write(payload.length >> 8);
                frame.write(payload.length);
            }
            frame.write(mask);
            for (int i = 0; i < payload.length; i++) {
                frame.write(payload[i] ^ mask[i % 4]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        Map<String, Object> next() throws Exception {
            for (;;) {
                int first = in.read();
                int second = in.read();
                int opcode = first & 0x0f;
                long length = second & 0x7f;
                if (length == 126) {
                    length = (in.read() << 8) | in.read();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | in.read();
                    }
                }
                byte[] payload = in.readNBytes((int) length);
                if (opcode == 0x2) {
                    String path = (String) waitingBinary.remove("binary");
                    String[] keys = path.split("\\.");
                    Map<String, Object> at = waitingBinary;
                    for (int i = 0; i < keys.length - 1; i++) {
                        at = Json.object(at.get(keys[i]));
                    }
                    at.put(keys[keys.length - 1], payload);
                    Map<String, Object> whole = waitingBinary;
                    waitingBinary = null;
                    return whole;
                }
                Map<String, Object> message = Json.object(
                        Json.parse(new String(payload, StandardCharsets.UTF_8)));
                if (message.get("binary") instanceof String) {
                    waitingBinary = message;
                    continue;
                }
                return message;
            }
        }

        void close() throws Exception {
            out.close();
            serving.join(5000);
        }
    }
}
