package com.example.webchat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WebChatServer {
    private static final int DEFAULT_PORT = 8080;
    private static final String WEB_ROOT = "public";
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final Map<String, Room> rooms = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        new WebChatServer().start(port);
    }

    private void start(int port) throws IOException {
        ServerSocket server = bindServer(port);
        ExecutorService executor = Executors.newCachedThreadPool();
        System.out.println("Java WebChat is running at http://localhost:" + server.getLocalPort());

        while (true) {
            Socket socket = server.accept();
            executor.submit(() -> handleConnection(socket));
        }
    }

    private static ServerSocket bindServer(int requestedPort) throws IOException {
        IOException lastFailure = null;
        int lastPort = requestedPort + 10;

        for (int port = requestedPort; port <= lastPort; port++) {
            try {
                ServerSocket server = new ServerSocket();
                server.bind(new InetSocketAddress(port));
                if (port != requestedPort) {
                    System.out.println("Port " + requestedPort + " was busy, using " + port + " instead.");
                }
                return server;
            } catch (BindException exception) {
                lastFailure = exception;
            }
        }

        throw new BindException("Ports " + requestedPort + "-" + lastPort + " are already in use: " + lastFailure);
    }

    private void handleConnection(Socket socket) {
        try {
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            HttpRequest request = readHttpRequest(input);
            if (request == null) {
                socket.close();
                return;
            }

            if (!"GET".equalsIgnoreCase(request.method)) {
                writeHttpResponse(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", new byte[0]);
                socket.close();
                return;
            }

            if ("/ws".equals(request.path) && "websocket".equalsIgnoreCase(request.headers.get("upgrade"))) {
                String key = request.headers.get("sec-websocket-key");
                if (key == null) {
                    writeHttpResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", new byte[0]);
                    socket.close();
                    return;
                }
                output.write((
                        "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: " + acceptKey(key) + "\r\n" +
                                "\r\n"
                ).getBytes(StandardCharsets.US_ASCII));
                output.flush();
                new Client(socket, input, output).runReadLoop();
                return;
            }

            serveStatic(request.path, output);
            socket.close();
        } catch (IOException ignored) {
            try {
                socket.close();
            } catch (IOException ignoredAgain) {
            }
        }
    }

    private static HttpRequest readHttpRequest(InputStream input) throws IOException {
        String requestLine = readAsciiLine(input);
        if (requestLine == null || requestLine.isBlank()) {
            return null;
        }

        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            return null;
        }

        Map<String, String> headers = new HashMap<>();
        String line;
        while ((line = readAsciiLine(input)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
            }
        }

        String path = URLDecoder.decode(parts[1].split("\\?", 2)[0], StandardCharsets.UTF_8);
        return new HttpRequest(parts[0], path, headers);
    }

    private static String readAsciiLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\r') {
                continue;
            }
            if (b == '\n') {
                break;
            }
            line.write(b);
        }
        if (b == -1 && line.size() == 0) {
            return null;
        }
        return line.toString(StandardCharsets.US_ASCII);
    }

    private static void serveStatic(String requestPath, OutputStream output) throws IOException {
        String rawPath = requestPath.equals("/") ? "/index.html" : requestPath;
        Path root = Path.of(WEB_ROOT).toAbsolutePath().normalize();
        Path file = root.resolve(rawPath.substring(1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            writeHttpResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8));
            return;
        }

        writeHttpResponse(output, 200, "OK", contentType(file), Files.readAllBytes(file));
    }

    private static void writeHttpResponse(OutputStream output, int status, String reason, String contentType, byte[] body) throws IOException {
        output.write((
                "HTTP/1.1 " + status + " " + reason + "\r\n" +
                        "Content-Type: " + contentType + "\r\n" +
                        "Content-Length: " + body.length + "\r\n" +
                        "Connection: close\r\n" +
                        "\r\n"
        ).getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    private record HttpRequest(String method, String path, Map<String, String> headers) {
    }

    private final class Client {
        private final String id = UUID.randomUUID().toString();
        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private volatile String roomId;
        private volatile String name = "Guest";

        private Client(Socket socket, InputStream input, OutputStream output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
        }

        private void runReadLoop() {
            try {
                send(json("type", "hello", "id", id));
                while (true) {
                    String message = readFrame(input);
                    if (message == null) {
                        break;
                    }
                    handleMessage(message);
                }
            } catch (IOException ignored) {
                // Browser closed the socket.
            } finally {
                leaveRoom();
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }

        private void handleMessage(String raw) throws IOException {
            String type = extractJsonString(raw, "type");
            if (type == null) {
                return;
            }

            switch (type) {
                case "join" -> joinRoom(
                        valueOrDefault(extractJsonString(raw, "room"), "lobby"),
                        valueOrDefault(extractJsonString(raw, "name"), "Guest")
                );
                case "chat" -> {
                    Room room = currentRoom();
                    if (room != null) {
                        room.broadcast(json(
                                "type", "chat",
                                "from", id,
                                "name", name,
                                "text", valueOrDefault(extractJsonString(raw, "text"), ""),
                                "sentAt", Instant.now().toString()
                        ));
                    }
                }
                case "signal" -> {
                    Room room = currentRoom();
                    if (room != null) {
                        String to = extractJsonString(raw, "to");
                        String signal = extractJsonObject(raw, "signal");
                        if (to != null && signal != null) {
                            room.sendTo(to, "{\"type\":\"signal\",\"from\":\"" + escape(id) + "\",\"signal\":" + signal + "}");
                        }
                    }
                }
                default -> {
                }
            }
        }

        private void joinRoom(String nextRoomId, String nextName) throws IOException {
            leaveRoom();
            this.roomId = nextRoomId.replaceAll("[^a-zA-Z0-9_-]", "").trim();
            if (this.roomId.isEmpty()) {
                this.roomId = "lobby";
            }
            this.name = nextName.trim().isEmpty() ? "Guest" : nextName.trim();

            Room room = rooms.computeIfAbsent(roomId, Room::new);
            room.add(this);

            send("{\"type\":\"joined\",\"id\":\"" + escape(id) + "\",\"room\":\"" + escape(room.id) + "\",\"peers\":" + room.peerList(id) + "}");
            room.broadcastExcept(id, json("type", "peer-joined", "id", id, "name", name));
        }

        private void leaveRoom() {
            Room room = currentRoom();
            if (room == null) {
                return;
            }
            room.remove(id);
            room.broadcastExcept(id, json("type", "peer-left", "id", id));
            if (room.isEmpty()) {
                rooms.remove(room.id, room);
            }
            roomId = null;
        }

        private Room currentRoom() {
            return roomId == null ? null : rooms.get(roomId);
        }

        private synchronized void send(String text) throws IOException {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            output.write(encodeTextFrame(payload));
            output.flush();
        }
    }

    private static final class Room {
        private final String id;
        private final Map<String, Client> clients = new ConcurrentHashMap<>();

        private Room(String id) {
            this.id = id;
        }

        private void add(Client client) {
            clients.put(client.id, client);
        }

        private void remove(String clientId) {
            clients.remove(clientId);
        }

        private boolean isEmpty() {
            return clients.isEmpty();
        }

        private void sendTo(String clientId, String message) {
            Client client = clients.get(clientId);
            if (client != null) {
                trySend(client, message);
            }
        }

        private void broadcast(String message) {
            clients.values().forEach(client -> trySend(client, message));
        }

        private void broadcastExcept(String excludedClientId, String message) {
            clients.values().stream()
                    .filter(client -> !Objects.equals(client.id, excludedClientId))
                    .forEach(client -> trySend(client, message));
        }

        private String peerList(String excludedClientId) {
            StringBuilder builder = new StringBuilder("[");
            boolean first = true;
            for (Client client : clients.values()) {
                if (Objects.equals(client.id, excludedClientId)) {
                    continue;
                }
                if (!first) {
                    builder.append(',');
                }
                builder.append("{\"id\":\"").append(escape(client.id)).append("\",\"name\":\"").append(escape(client.name)).append("\"}");
                first = false;
            }
            return builder.append(']').toString();
        }

        private static void trySend(Client client, String message) {
            try {
                client.send(message);
            } catch (IOException ignored) {
            }
        }
    }

    private static String readFrame(InputStream input) throws IOException {
        int firstByte = input.read();
        if (firstByte == -1) {
            return null;
        }
        int secondByte = input.read();
        if (secondByte == -1) {
            return null;
        }

        int opcode = firstByte & 0x0F;
        if (opcode == 0x8) {
            return null;
        }
        if (opcode != 0x1) {
            throw new IOException("Only text frames are supported");
        }

        boolean masked = (secondByte & 0x80) != 0;
        long length = secondByte & 0x7F;
        if (length == 126) {
            length = ByteBuffer.wrap(input.readNBytes(2)).getShort() & 0xFFFF;
        } else if (length == 127) {
            length = ByteBuffer.wrap(input.readNBytes(8)).getLong();
        }
        if (length > 1_000_000) {
            throw new IOException("Frame too large");
        }

        byte[] mask = masked ? input.readNBytes(4) : new byte[0];
        byte[] payload = input.readNBytes((int) length);
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static byte[] encodeTextFrame(byte[] payload) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81);
        if (payload.length <= 125) {
            frame.write(payload.length);
        } else if (payload.length <= 65_535) {
            frame.write(126);
            frame.write((payload.length >>> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(127);
            for (int i = 7; i >= 0; i--) {
                frame.write((payload.length >>> (8 * i)) & 0xFF);
            }
        }
        frame.writeBytes(payload);
        return frame.toByteArray();
    }

    private static String acceptKey(String key) throws IOException {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key + WS_MAGIC).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception exception) {
            throw new IOException("Could not create websocket accept key", exception);
        }
    }

    private static String extractJsonString(String json, String key) {
        String quotedKey = "\"" + key + "\"";
        int keyIndex = json.indexOf(quotedKey);
        if (keyIndex < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyIndex + quotedKey.length());
        int start = json.indexOf('"', colon + 1);
        if (colon < 0 || start < 0) {
            return null;
        }

        StringBuilder value = new StringBuilder();
        boolean escaping = false;
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaping) {
                value.append(switch (c) {
                    case '"', '\\', '/' -> c;
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    default -> c;
                });
                escaping = false;
            } else if (c == '\\') {
                escaping = true;
            } else if (c == '"') {
                return value.toString();
            } else {
                value.append(c);
            }
        }
        return null;
    }

    private static String extractJsonObject(String json, String key) {
        String quotedKey = "\"" + key + "\"";
        int keyIndex = json.indexOf(quotedKey);
        if (keyIndex < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyIndex + quotedKey.length());
        int start = json.indexOf('{', colon + 1);
        if (colon < 0 || start < 0) {
            return null;
        }

        int depth = 0;
        boolean inString = false;
        boolean escaping = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaping) {
                escaping = false;
                continue;
            }
            if (c == '\\') {
                escaping = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return json.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String json(String... fields) {
        if (fields.length % 2 != 0) {
            throw new IllegalArgumentException("Fields must be key/value pairs");
        }
        StringBuilder builder = new StringBuilder("{");
        for (int i = 0; i < fields.length; i += 2) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append('"').append(escape(fields[i])).append("\":\"").append(escape(fields[i + 1])).append('"');
        }
        return builder.append('}').toString();
    }

    private static String valueOrDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static String escape(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static String contentType(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (name.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (name.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (name.endsWith(".svg")) {
            return "image/svg+xml";
        }
        return "application/octet-stream";
    }
}
