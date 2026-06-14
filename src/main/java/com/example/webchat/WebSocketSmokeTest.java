package com.example.webchat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class WebSocketSmokeTest {
    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "ws://localhost:8080/ws";
        List<String> messages = new ArrayList<>();
        CountDownLatch chatReceived = new CountDownLatch(1);

        WebSocket socket = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .buildAsync(URI.create(url), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        String message = data.toString();
                        messages.add(message);
                        if (message.contains("\"type\":\"chat\"") && message.contains("Smoke test")) {
                            chatReceived.countDown();
                        }
                        webSocket.request(1);
                        return null;
                    }
                })
                .join();

        socket.sendText("{\"type\":\"join\",\"room\":\"smoke\",\"name\":\"Tester\"}", true).join();
        socket.sendText("{\"type\":\"chat\",\"text\":\"Smoke test\"}", true).join();

        if (!chatReceived.await(3, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Did not receive chat echo. Messages: " + messages);
        }

        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        System.out.println("WebSocket smoke test passed");
    }
}
