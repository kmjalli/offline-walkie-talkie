package com.mjalli.offlinewalkietalkie;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;

public class WebServer {
    private SSLServerSocket serverSocket;
    private boolean isRunning = false;
    private Thread serverThread;
    private final List<Socket> connectedClients = Collections.synchronizedList(new ArrayList<>());

    private LinkedHashSet<Socket> queue = new LinkedHashSet<>();
    private Context context;

    public WebServer(Context context, final int port) {
        this.context = context;
        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    KeyStore keyStore = KeyStore.getInstance("PKCS12");
                    InputStream keystoreStream = context.getResources().openRawResource(R.raw.walkietalkie);

                    keyStore.load(keystoreStream, "password".toCharArray());

                    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                    kmf.init(keyStore, "password".toCharArray());

                    SSLContext sslContext = SSLContext.getInstance("TLS");
                    sslContext.init(kmf.getKeyManagers(), null, null);

                    SSLServerSocketFactory ssf = sslContext.getServerSocketFactory();
                    serverSocket = (SSLServerSocket) ssf.createServerSocket(port);

                    isRunning = true;
                    System.out.println("--> Secure HTTPS/WSS Server initiated on port " + port);

                    while (isRunning) {
                        final Socket clientSocket = serverSocket.accept();
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(clientSocket);
                            }
                        }).start();
                    }
                } catch (Exception e) {
                    System.out.println("--> Failed to initialize SSL Server: " + e.getMessage());
                    e.printStackTrace();
                }
            }
        });
    }

    public void start() {
        if (serverThread != null && !serverThread.isAlive()) {
            serverThread.start();
        }
    }

    public void stop() {
        isRunning = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException e) { e.printStackTrace(); }
        }
        synchronized (connectedClients) {
            for (Socket socket : connectedClients) {
                try { socket.close(); } catch (IOException ignored) {}
            }
            connectedClients.clear();
        }
    }

    private void handleClient(Socket socket) {
        try {
            InputStream inStr = socket.getInputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(inStr));
            OutputStream out = socket.getOutputStream();

            String firstLine = in.readLine();
            if (firstLine == null) return;

            String webSocketKey = null;
            boolean isWebSocketRequest = false;

            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty() || line.trim().isEmpty()) {
                    break;
                }
                String lowerLine = line.toLowerCase();
                if (lowerLine.startsWith("sec-websocket-key:")) {
                    webSocketKey = line.substring(line.indexOf(":") + 1).trim();
                } else if (lowerLine.startsWith("upgrade:") && lowerLine.contains("websocket")) {
                    isWebSocketRequest = true;
                }
            }

            if (!isWebSocketRequest) {
                serveHtmlPage(out);
                socket.close();
                return;
            }

            if (isWebSocketRequest && webSocketKey != null) {
                performWebSocketHandshake(out, webSocketKey);
                connectedClients.add(socket);
                listenForWebSocketFrames(socket, inStr);
            } else {
                socket.close();
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            connectedClients.remove(socket);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void serveHtmlPage(OutputStream out) throws IOException {
        String html = "<!DOCTYPE html><html><head><title>Offline Walkie-Talkie</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1.0, user-scalable=no'>"
                + "<style>"
                + "body{font-family:sans-serif; text-align:center; padding:20px; background:#121212; color:#e0e0e0; user-select:none;}"
                + ".card{background:#1e1e1e; padding:30px; border-radius:16px; box-shadow:0 8px 16px rgba(0,0,0,0.5); display:inline-block; max-width:400px; width:100%; box-sizing:border-box;}"
                + "#status{color:#ff9800; font-weight:bold;}"
                + ".action-btn{background:#4caf50; color:white; border:none; padding:12px 24px; font-size:16px; font-weight:bold; border-radius:8px; cursor:pointer; margin-top:15px; width:100%; outline:none;}"
                + ".ptt-btn{width:180px; height:180px; border-radius:50%; border:none; background:#e53935; color:white; font-size:20px; font-weight:bold; margin:30px auto; cursor:pointer; box-shadow:0 0 20px rgba(229,57,53,0.4); display:none; align-items:center; justify-content:center; transition:transform 0.1s, background-color 0.1s; outline:none; -webkit-tap-highlight-color:transparent;}"
                + ".ptt-btn:active{background:#b71c1c; transform:scale(0.95); box-shadow:0 0 30px rgba(229,57,53,0.8);}"
                + "</style></head>"
                + "<body><div class='card'><h2>Offline Walkie-Talkie</h2>"
                + "<p>System Status: <span id='status'>Offline</span></p>"
                + "<button id='connectBtn' class='action-btn'>CONNECT TO HUB</button>"
                + "<button id='ptt' class='ptt-btn'>HOLD TO<br>TALK</button>"
                + "<p id='hint' style='font-size:12px; color:#888; display:none;'>Release button to listen</p></div>"
                + "<script>\n" +
                "        var ws;\n" +
                "        var pttButton = document.getElementById('ptt');\n" +
                "        var connectButton = document.getElementById('connectBtn');\n" +
                "        var hintText = document.getElementById('hint');\n" +
                "        var localStream;\n" +
                "        var activeSpeaker = false;\n" +
                "        var requestedToTalk = false;\n" +
                "        \n" +
                "        var audioCtx = null;\n" +
                "        var micSource = null;\n" +
                "        var workletNode = null;\n" +
                "        var nextPlaybackTime = 0;\n" +
                "\n" +
                "        var workletCode = `\n" +
                "            class VoiceProcessor extends AudioWorkletProcessor {\n" +
                "                constructor() {\n" +
                "                    super();\n" +
                "                    this.BUFFER_SIZE = 1024; \n" +
                "                    this.buffer = new Float32Array(this.BUFFER_SIZE);\n" +
                "                    this.bufferIndex = 0;\n" +
                "                }\n" +
                "\n" +
                "                process(inputs, outputs, parameters) {\n" +
                "                    const input = inputs[0];\n" +
                "                    if (input && input.length > 0) {\n" +
                "                        const channelData = input[0];\n" +
                "                        for (let i = 0; i < channelData.length; i++) {\n" +
                "                            this.buffer[this.bufferIndex++] = channelData[i];\n" +
                "                            if (this.bufferIndex >= this.BUFFER_SIZE) {\n" +
                "                                const int16Buffer = new Int16Array(this.BUFFER_SIZE);\n" +
                "                                for (let j = 0; j < this.BUFFER_SIZE; j++) {\n" +
                "                                    let s = Math.max(-1, Math.min(1, this.buffer[j]));\n" +
                "                                    int16Buffer[j] = s < 0 ? s * 0x8000 : s * 0x7FFF;\n" +
                "                                }\n" +
                "                                this.port.postMessage(int16Buffer);\n" +
                "                                this.buffer = new Float32Array(this.BUFFER_SIZE);\n" +
                "                                this.bufferIndex = 0;\n" +
                "                            }\n" +
                "                        }\n" +
                "                    }\n" +
                "                    return true;\n" +
                "                }\n" +
                "            }\n" +
                "            registerProcessor('voice-processor', VoiceProcessor);\n" +
                "        `;\n" +
                "\n" +
                "        connectButton.onclick = function() {\n" +
                "            document.getElementById('status').innerText = 'Connecting...';\n" +
                "            document.getElementById('status').style.color = '#ff9800';\n" +
                "            \n" +
                "            try {\n" +
                "                window.AudioContext = window.AudioContext || window.webkitAudioContext;\n" +
                "                audioCtx = new AudioContext({ sampleRate: 16000 }); \n" +
                "                \n" +
                "                var buffer = audioCtx.createBuffer(1, 1, 16000);\n" +
                "                var dummyNode = audioCtx.createBufferSource();\n" +
                "                dummyNode.buffer = buffer;\n" +
                "                dummyNode.connect(audioCtx.destination);\n" +
                "                dummyNode.start(0);\n" +
                "                if (audioCtx.state === 'suspended') { audioCtx.resume(); }\n" +
                "            } catch(e) { console.error(\"Audio Context initialization failed:\", e); }\n" +
                "\n" +
                "            var protocol = window.location.protocol === 'https:' ? 'wss://' : 'ws://';\n" +
                "            ws = new WebSocket(protocol + window.location.host + '/');\n" +
                "            ws.binaryType = 'arraybuffer';\n" +
                "            \n" +
                "            ws.onopen = function() {\n" +
                "                document.getElementById('status').innerText = 'Online';\n" +
                "                document.getElementById('status').style.color = '#4caf50';\n" +
                "                connectButton.style.display = 'none';\n" +
                "                pttButton.style.display = 'flex';\n" +
                "                hintText.style.display = 'block';\n" +
                "                \n" +
                "                navigator.mediaDevices.getUserMedia({ audio: true, video: false })\n" +
                "                    .then(function(stream) { \n" +
                "                        localStream = stream;\n" +
                "                        return setupAudioWorklet(); \n" +
                "                    })\n" +
                "                    .catch(function(err) { alert('System mic init failed: ' + err.message); });\n" +
                "            };\n" +
                "            \n" +
                "            ws.onclose = function() {\n" +
                "                document.getElementById('status').innerText = 'Disconnected';\n" +
                "                document.getElementById('status').style.color = '#f44336';\n" +
                "                pttButton.style.display = 'none';\n" +
                "                connectButton.style.display = 'block';\n" +
                "                hintText.style.display = 'none';\n" +
                "            };\n" +
                "            \n" +
                "            ws.onmessage = function(event) {\n" +
                "                if (activeSpeaker) return; \n" +
                "\n" +
                "                if (event.data instanceof ArrayBuffer) {\n" +
                "                    var int16Data = new Int16Array(event.data);\n" +
                "                    var floatSamples = new Float32Array(int16Data.length);\n" +
                "                    for (var i = 0; i < int16Data.length; i++) {\n" +
                "                        floatSamples[i] = int16Data[i] < 0 ? int16Data[i] / 0x8000 : int16Data[i] / 0x7FFF;\n" +
                "                    }\n" +
                "                    queueAndPlayAudio(floatSamples);\n" +
                "                }\n" +
                "            };\n" +
                "        };\n" +
                "\n" +
                "        function setupAudioWorklet() {\n" +
                "            var dataUrl = 'data:text/javascript;base64,' + btoa(unescape(encodeURIComponent(workletCode)));\n" +
                "            \n" +
                "            return audioCtx.audioWorklet.addModule(dataUrl).then(function() {\n" +
                "                micSource = audioCtx.createMediaStreamSource(localStream);\n" +
                "                workletNode = new AudioWorkletNode(audioCtx, 'voice-processor');\n" +
                "                \n" +
                "                workletNode.port.onmessage = function(event) {\n" +
                "                    if (!activeSpeaker || !ws || ws.readyState !== WebSocket.OPEN) return;\n" +
                "                    \n" +
                "                    var int16PCM = event.data;console.log(int16PCM.buffer); \n" +
                "                    var arrayBuffer = new ArrayBuffer(4+int16PCM.byteLength);\n" +
                "                    var view = new DataView(int16PCM.buffer, 4);\n" +
                "                    view.setUint8(0, 0xAA);\n" +
                "                    view.setUint8(1, 0x01);\n" +
                "                    view.setUint8(2, 0, true);\n" +
                "                    ws.send(int16PCM.buffer);\n" +
                "                };\n" +
                "\n" +
                "                micSource.connect(workletNode);\n" +
                "                workletNode.connect(audioCtx.destination);\n" +
                "                console.log(\"--> Isolated low-latency Worklet running.\");\n" +
                "            });\n" +
                "        }\n" +
                "\n" +
                "        function queueAndPlayAudio(floatArray) {\n" +
                "            if (!audioCtx) return;\n" +
                "            \n" +
                "            if (audioCtx.state === 'suspended') { audioCtx.resume(); }\n" +
                "            \n" +
                "            var audioBuffer = audioCtx.createBuffer(1, floatArray.length, 16000);\n" +
                "            audioBuffer.getChannelData(0).set(floatArray);\n" +
                "            \n" +
                "            var bufferSource = audioCtx.createBufferSource();\n" +
                "            bufferSource.buffer = audioBuffer;\n" +
                "            bufferSource.connect(audioCtx.destination);\n" +
                "            \n" +
                "            var currentTime = audioCtx.currentTime;\n" +
                "            if (nextPlaybackTime < currentTime) {\n" +
                "                nextPlaybackTime = currentTime + 0.04;\n" +
                "            }\n" +
                "            \n" +
                "            bufferSource.start(nextPlaybackTime);\n" +
                "            nextPlaybackTime += audioBuffer.duration;\n" +
                "        }\n" +
                "\n" +
                "        var startTransmission = function(e) {\n" +
                "            e.preventDefault();\n" +
                "            if (activeSpeaker) return;\n" +
                "            \n" +
                "            activeSpeaker = true;\n" +
                "            pttButton.style.background = '#b71c1c';\n" +
                "            nextPlaybackTime = 0; \n" +
                "            if (audioCtx && audioCtx.state === 'suspended') { audioCtx.resume(); }\n" +
                "        };\n" +
                "        var requestTransmission = function(e){\n" +
                "           e.preventDefault();\n"+
                "           if(requestedToTalk) return;\n" +
                "           requestedToTalk = true;\n" +
                "           \n" +
                "           ws.send(JSON.stringify({ action: 'QUEUE' }));\n" +
                "           };\n" +
                "           \n" +
                "        var cancelRequest = function(e){\n" +
                "           e.preventDefault();\n" +
                "           //if(activeSpeaker) stopTransmission();\n" +
                "           requestedToTalk = false;\n" +
                "           ws.send(JSON.stringify({ action: 'CANCEL' }));\n" +
                "           };\n" +
                "        \n" +
                "\n" +
                "        var stopTransmission = function(e) {\n" +
                "            e.preventDefault();\n" +
                "            if (!activeSpeaker) return;\n" +
                "            activeSpeaker = false;\n" +
                "            pttButton.style.background = '#e53935';\n" +
                "        };\n" +
                "\n" +
                "        pttButton.addEventListener('mousedown', startTransmission);\n" +
                "        pttButton.addEventListener('mouseup', stopTransmission);\n" +
                "        pttButton.addEventListener('touchstart', startTransmission);\n" +
                "        pttButton.addEventListener('touchend', stopTransmission);\n" +
                "    </script></body></html>";

        byte[] responseBytes = html.getBytes("UTF-8");
        String httpResponse = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html; charset=UTF-8\r\n"
                + "Content-Length: " + responseBytes.length + "\r\n"
                + "Connection: close\r\n\r\n";

        out.write(httpResponse.getBytes("UTF-8"));
        out.write(responseBytes);
        out.flush();
    }

    private void performWebSocketHandshake(OutputStream out, String key) throws Exception {
        String acceptKey = key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] sha1Hash = md.digest(acceptKey.getBytes("UTF-8"));
        String encodedKey = android.util.Base64.encodeToString(sha1Hash, android.util.Base64.NO_WRAP).trim();

        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 101 Switching Protocols\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");
        sb.append("Sec-WebSocket-Accept: ").append(encodedKey).append("\r\n");
        sb.append("\r\n");

        out.write(sb.toString().getBytes("US-ASCII"));
        out.flush();
    }

    private void listenForWebSocketFrames(Socket clientSocket, InputStream in) {
        byte[] headerBuffer = new byte[2];
        try {
            while (isRunning) {
                int bytesRead = in.read(headerBuffer, 0, 2);
                if (bytesRead == -1) break;
                System.out.println("--->Header Buffer byte 1: " + (headerBuffer[0]));
                System.out.println("--->Header Buffer Byte 2: " + (headerBuffer[1]));
                int opcode = headerBuffer[0] & 0x0F;
                if (opcode == 0x8) break;
                System.out.println("--->Opcode: " + opcode);
                int b2 = headerBuffer[1] & 0xFF;
                boolean isMasked = (b2 & 0x80) != 0;
                long payloadLen = b2 & 0x7F;

                if (payloadLen == 126) {
                    System.out.println("--->Payload length = 126");
                    byte[] extendedLen = new byte[2];
                    if (in.read(extendedLen) < 2) break;
                    payloadLen = ((extendedLen[0] & 0xFF) << 8) | (extendedLen[1] & 0xFF);
                } else if (payloadLen == 127) {
                    System.out.println("--->Payload length = 127");
                    byte[] extendedLen = new byte[8];
                    if (in.read(extendedLen) < 8) break;
                    payloadLen = 0;
                    for (int i = 0; i < 8; i++) {
                        payloadLen = (payloadLen << 8) | (extendedLen[i] & 0xFF);
                    }
                } else {
                    System.out.println("--->Payload:" + payloadLen);
                    byte[] b = new byte[4];
                    int bLen = in.read(b);
                    for(int i = 0; i < bLen; i++){
                        System.out.print(b[i] + " ");
                    }
                }

                byte[] maskingKey = new byte[4];
                if (isMasked) {
                    if (in.read(maskingKey) < 4) break;
                }

                byte[] payload = new byte[(int) payloadLen];
                int totalRead = 0;
                while (totalRead < payloadLen) {
                    int read = in.read(payload, totalRead, (int) payloadLen - totalRead);
                    if (read == -1) break;
                    totalRead += read;
                }

                if (isMasked) {
                    for (int i = 0; i < payloadLen; i++) {
                        payload[i] = (byte) (payload[i] ^ maskingKey[i % 4]);
                    }
                }

                if (opcode == 0x1) {
                    String jsonText = new String(payload, StandardCharsets.UTF_8);
                    handleTextCommand(jsonText);
                }

                if (opcode == 0x2) {
                    broadcastFrame(opcode, payload, clientSocket);
                }
            }
        } catch (IOException ignored) {
        } finally {
            connectedClients.remove(clientSocket);
            try { clientSocket.close(); } catch (IOException ignored) {}
        }
    }


    private void handleTextCommand(String jsonText) {
        System.out.println("\n---> Handle text command");
        System.out.println("---> Json text: " + jsonText);
        try {
            JSONObject json = new JSONObject(jsonText);
            String action = json.optString("action", "");
            System.out.println("---> Action: " + action);
            switch (action) {
                case "QUEUE":
                    System.out.println("--> Status: Client added to queue.");
                    // TODO Execute Android Queue Logic here
                    break;
                case "CANCEL":
                    System.out.println("--> Status: Client removed from queue.");
                    // TODO Execute Android Cancel Logic here
                    break;
                default:
                    System.out.println("Unknown text command: " + action);
            }
        } catch (Exception e) {
            System.err.println("Failed to parse command JSON: " + e.getMessage());
        }
    }

    private void broadcastFrame(int opcode, byte[] payload, Socket senderSocket) {
        for(int i = 0; i < payload.length; i++){
            System.out.print(payload[i] + " ");
        }
        synchronized (connectedClients) {
            for (Socket client : connectedClients) {
                if (client != senderSocket && !client.isClosed()) {
                    try {
                        OutputStream out = client.getOutputStream();
                        out.write(0x80 | opcode);
                        if (payload.length <= 125) {
                            out.write(payload.length);
                        } else if (payload.length <= 65535) {
                            out.write(126);
                            out.write((payload.length >> 8) & 0xFF);
                            out.write(payload.length & 0xFF);
                        } else {
                            out.write(127);
                            for (int i = 7; i >= 0; i--) {
                                out.write((int) ((payload.length >> (i * 8)) & 0xFF));
                            }
                        }
                        out.write(payload);
                        out.flush();
                    } catch (IOException ignored) {}
                }
            }
        }
    }
}