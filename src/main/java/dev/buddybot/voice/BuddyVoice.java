package dev.buddybot.voice;

import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.EntityAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import dev.buddybot.Brain;
import dev.buddybot.BuddyEntity;
import dev.buddybot.BuddyMod;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Bridges Simple Voice Chat (48 kHz) and Gemini Live (16 kHz in, 24 kHz out). */
public class BuddyVoice implements VoicechatPlugin, Brain.Speaker {
    private static final int FRAME = 960; // 20 ms at 48 kHz

    private volatile VoicechatServerApi api;
    private OpusDecoder decoder;
    private long lastMicPacket;
    private boolean talking;

    private final Queue<short[]> frames = new ArrayDeque<>();
    private short[] partial = new short[FRAME];
    private int filled;
    private boolean turnOpen;
    private int starved;
    private AudioPlayer player;

    @Override
    public String getPluginId() {
        return "buddybot";
    }

    @Override
    public void registerEvents(EventRegistration events) {
        events.registerEvent(VoicechatServerStartedEvent.class, event -> {
            api = event.getVoicechat();
            synchronized (this) {
                decoder = null;
                player = null;
                frames.clear();
            }
            Brain.speaker = this;
        });
        events.registerEvent(MicrophonePacketEvent.class, this::onMicrophone);
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "buddybot-voice");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleAtFixedRate(this::endOfSpeech, 100, 100, TimeUnit.MILLISECONDS);
    }

    private void onMicrophone(MicrophonePacketEvent event) {
        if (event.getSenderConnection() == null) return;
        UUID owner = Brain.owner();
        if (owner == null || !owner.equals(event.getSenderConnection().getPlayer().getUuid())) return;
        byte[] opus = event.getPacket().getOpusEncodedData();
        if (opus.length == 0) return;
        short[] pcm;
        synchronized (this) {
            if (decoder == null || decoder.isClosed()) decoder = api.createDecoder();
            pcm = decoder.decode(opus);
            lastMicPacket = System.currentTimeMillis();
            talking = true;
        }
        // 48 kHz to 16 kHz by averaging groups of three samples.
        byte[] out = new byte[pcm.length / 3 * 2];
        for (int i = 0; i < pcm.length / 3; i++) {
            int s = (pcm[i * 3] + pcm[i * 3 + 1] + pcm[i * 3 + 2]) / 3;
            out[i * 2] = (byte) s;
            out[i * 2 + 1] = (byte) (s >> 8);
        }
        Brain.hearAudio(out);
    }

    /** Simple Voice Chat sends nothing when you stop, so add silence for Gemini to detect the end. */
    private void endOfSpeech() {
        try {
            synchronized (this) {
                if (!talking || System.currentTimeMillis() - lastMicPacket < 300) return;
                talking = false;
                if (decoder != null) decoder.resetState();
            }
            Brain.hearAudio(new byte[16000 * 2]); // one second of silence
        } catch (RuntimeException e) {
            BuddyMod.LOG.warn("Voice timer failed", e);
        }
    }

    @Override
    public synchronized void play(byte[] pcm24k) {
        turnOpen = true;
        // 24 kHz to 48 kHz by interpolating one sample between each pair.
        int samples = pcm24k.length / 2;
        for (int i = 0; i < samples; i++) {
            short current = sample(pcm24k, i);
            short next = i + 1 < samples ? sample(pcm24k, i + 1) : current;
            push(current);
            push((short) ((current + next) / 2));
        }
        start();
    }

    private static short sample(byte[] pcm, int i) {
        return (short) ((pcm[i * 2] & 0xff) | (pcm[i * 2 + 1] << 8));
    }

    private void push(short s) {
        partial[filled++] = s;
        if (filled == FRAME) {
            frames.add(partial);
            partial = new short[FRAME];
            filled = 0;
        }
    }

    @Override
    public synchronized void turnDone() {
        turnOpen = false;
        if (filled > 0) {
            frames.add(partial); // the rest of the frame is already zero
            partial = new short[FRAME];
            filled = 0;
            start();
        }
    }

    @Override
    public synchronized void interrupt() {
        frames.clear();
        partial = new short[FRAME];
        filled = 0;
        turnOpen = false;
    }

    private void start() {
        BuddyEntity buddy = Brain.buddy();
        if (api == null || buddy == null || frames.isEmpty()) return;
        if (player != null && !player.isStopped()) return;
        EntityAudioChannel channel = api.createEntityAudioChannel(UUID.randomUUID(), api.fromEntity(buddy));
        if (channel == null) return;
        channel.setDistance(64);
        starved = 0;
        player = api.createAudioPlayer(channel, api.createEncoder(), this::nextFrame);
        player.setOnStopped(() -> {
            synchronized (this) {
                player = null;
                start(); // audio that arrived while the last player was closing
            }
        });
        player.startPlaying();
    }

    private synchronized short[] nextFrame() {
        short[] frame = frames.poll();
        if (frame != null) {
            starved = 0;
            return frame;
        }
        // Network gap in the middle of a sentence: send silence for up to two seconds.
        if (turnOpen && ++starved < 100) return new short[FRAME];
        return null;
    }
}
