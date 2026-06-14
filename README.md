# Java WebChat

A small Discord-style room chat built with Java and browser WebRTC.

Features:

- Text chat over a Java WebSocket server
- Webcam and microphone sharing through WebRTC
- Screen sharing through `getDisplayMedia`
- Room-based peer discovery and signaling
- No Maven or Gradle required

## Run

```powershell
.\scripts\run.ps1
```

Or run the commands directly:

```powershell
javac -d out src/main/java/com/example/webchat/WebChatServer.java
java -cp out com.example.webchat.WebChatServer
```

The server prints the URL to open. It starts on `8080` by default and automatically tries the next few ports if `8080` is already busy.

Open the same room in two browser tabs or two browsers to test chat, camera, and screen sharing locally.

## Test

In one terminal, start the server:

```powershell
.\scripts\run.ps1
```

In another terminal, run the WebSocket smoke test against the URL printed by the server:

```powershell
.\scripts\build.ps1
java -cp out com.example.webchat.WebSocketSmokeTest ws://localhost:8080/ws
```

If the server chose another port, replace `8080` in the smoke-test URL.

## Notes

This uses a mesh WebRTC model: every participant connects directly to every other participant. That is great for a prototype and small rooms, but production voice/video rooms usually need an SFU such as mediasoup, LiveKit, or Janus.

Camera, microphone, and screen capture require a secure browser context. `localhost` is treated as secure by modern browsers, so local development works.
