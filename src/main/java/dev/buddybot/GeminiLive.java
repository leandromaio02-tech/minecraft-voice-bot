package dev.buddybot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** One Gemini Live WebSocket session. */
final class GeminiLive implements WebSocket.Listener {
    private static final String URL = "wss://generativelanguage.googleapis.com/ws/"
            + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private final CompletableFuture<WebSocket> socket;
    private final CompletableFuture<WebSocket> ready = new CompletableFuture<>();
    private final ByteArrayOutputStream incoming = new ByteArrayOutputStream();
    private final StringBuilder transcript = new StringBuilder();
    private CompletableFuture<?> sendChain;
    private volatile boolean closed;

    GeminiLive(Config config, String resumeHandle) {
        // The key goes in a header so it never appears in a URL or a log line.
        socket = HttpClient.newHttpClient().newWebSocketBuilder()
                .header("x-goog-api-key", config.apiKey.strip())
                .buildAsync(URI.create(URL), this);
        socket.thenAccept(ws -> ws.sendText(setup(config, resumeHandle).toString(), true));
        socket.exceptionally(e -> {
            fail("could not connect. Check your internet and API key.");
            return null;
        });
        sendChain = ready;
    }

    boolean isClosed() {
        return closed;
    }

    boolean wasReady() {
        return ready.isDone() && !ready.isCompletedExceptionally();
    }

    private static JsonObject obj(String key, JsonElement value) {
        JsonObject o = new JsonObject();
        o.add(key, value);
        return o;
    }

    private static JsonObject str(String key, String value) {
        JsonObject o = new JsonObject();
        o.addProperty(key, value);
        return o;
    }

    private static JsonObject setup(Config config, String resumeHandle) {
        JsonObject setup = new JsonObject();
        setup.addProperty("model", "models/" + config.model);

        JsonObject generation = new JsonObject();
        JsonArray modalities = new JsonArray();
        modalities.add("AUDIO");
        generation.add("responseModalities", modalities);
        generation.add("speechConfig", obj("voiceConfig", obj("prebuiltVoiceConfig", str("voiceName", config.voice))));
        setup.add("generationConfig", generation);

        JsonArray parts = new JsonArray();
        parts.add(str("text", Persona.prompt(config)));
        setup.add("systemInstruction", obj("parts", parts));

        JsonArray tools = new JsonArray();
        tools.add(obj("functionDeclarations", Tools.declarations()));
        setup.add("tools", tools);

        setup.add("outputAudioTranscription", new JsonObject());
        setup.add("contextWindowCompression", obj("slidingWindow", new JsonObject()));
        setup.add("sessionResumption", resumeHandle == null ? new JsonObject() : str("handle", resumeHandle));
        return obj("setup", setup);
    }

    private synchronized void send(JsonObject message) {
        if (closed) return;
        String text = message.toString();
        // java.net.http allows only one send at a time, so queue them.
        sendChain = sendChain.thenCompose(ignored -> socket.join().sendText(text, true));
    }

    void sendText(String text) {
        send(obj("realtimeInput", str("text", text)));
    }

    void sendAudio(byte[] pcm16k) {
        if (!wasReady()) return; // never queue live audio
        JsonObject audio = str("data", Base64.getEncoder().encodeToString(pcm16k));
        audio.addProperty("mimeType", "audio/pcm;rate=16000");
        send(obj("realtimeInput", obj("audio", audio)));
    }

    void sendToolResult(String id, String name, String result) {
        JsonObject response = str("name", name);
        response.addProperty("id", id);
        response.add("response", str("result", result));
        JsonArray responses = new JsonArray();
        responses.add(response);
        send(obj("toolResponse", obj("functionResponses", responses)));
    }

    void close() {
        closed = true;
        socket.thenAccept(WebSocket::abort);
    }

    private void fail(String reason) {
        if (closed) return;
        closed = true;
        Brain.onClosed(this, reason);
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        collect(data.toString().getBytes(StandardCharsets.UTF_8), last);
        ws.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        collect(bytes, last);
        ws.request(1);
        return null;
    }

    private void collect(byte[] bytes, boolean last) {
        incoming.writeBytes(bytes);
        if (!last) return;
        String json = incoming.toString(StandardCharsets.UTF_8);
        incoming.reset();
        try {
            handle(JsonParser.parseString(json).getAsJsonObject());
        } catch (RuntimeException e) {
            BuddyMod.LOG.warn("Bad message from Gemini", e);
        }
    }

    private void handle(JsonObject message) {
        if (closed) return;
        if (message.has("setupComplete")) ready.complete(socket.join());

        if (message.has("serverContent")) {
            JsonObject content = message.getAsJsonObject("serverContent");
            if (content.has("interrupted")) {
                transcript.setLength(0);
                Brain.onInterrupted();
            }
            if (content.has("modelTurn") && content.getAsJsonObject("modelTurn").has("parts")) {
                for (JsonElement part : content.getAsJsonObject("modelTurn").getAsJsonArray("parts")) {
                    JsonObject p = part.getAsJsonObject();
                    if (p.has("inlineData")) {
                        Brain.onAudio(Base64.getDecoder().decode(p.getAsJsonObject("inlineData").get("data").getAsString()));
                    }
                }
            }
            if (content.has("outputTranscription")) {
                JsonObject t = content.getAsJsonObject("outputTranscription");
                if (t.has("text")) transcript.append(t.get("text").getAsString());
            }
            if (content.has("turnComplete")) {
                Brain.onTurnDone(transcript.toString());
                transcript.setLength(0);
            }
        }

        if (message.has("toolCall")) {
            for (JsonElement call : message.getAsJsonObject("toolCall").getAsJsonArray("functionCalls")) {
                JsonObject c = call.getAsJsonObject();
                Brain.onToolCall(this, c.get("id").getAsString(), c.get("name").getAsString(),
                        c.has("args") ? c.getAsJsonObject("args") : new JsonObject());
            }
        }

        if (message.has("sessionResumptionUpdate")) {
            JsonObject update = message.getAsJsonObject("sessionResumptionUpdate");
            if (update.has("newHandle")) Brain.onResumeHandle(update.get("newHandle").getAsString());
        }

        // The server is about to hang up: drop now, the next input reconnects with the resume handle.
        if (message.has("goAway")) {
            close();
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
        fail(status == WebSocket.NORMAL_CLOSURE ? "" : status + " " + reason);
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
        fail("connection error (" + error.getClass().getSimpleName() + ")");
    }
}
