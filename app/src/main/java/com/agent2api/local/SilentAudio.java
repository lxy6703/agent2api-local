package com.agent2api.local;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 静音音频保活：让系统把本软件当作「正在播放媒体的音频应用」，从而在厂商的后台冻结/清理里
 * 获得音频应用优先级。
 *
 * <p>播放降级链：STATIC 8000 → STATIC 44100 → STATIC 48000 → STREAM 44100（喂数据线程）→ MediaPlayer+静音 WAV。
 *
 * <p>避让（只 pause，绝不 requestAudioFocus）：API26+ AudioPlaybackCallback；通话 getMode()!=MODE_NORMAL。
 * 三重防自激：(a) 反射拿不到 uid → 视为未知跳过；(b) 判定别人在放时先暂停自己 400ms 再复查；(c) 回调 300ms 节流。
 *
 * <p>另发一条 MediaStyle 常驻通知，通知栏才会出现媒体卡片（不是前台服务通知）。
 */
final class SilentAudio {

    private static final String TAG = "MagpieSilentAudio";
    private static final int NOTIF_ID = 9112;
    private static final String CHANNEL = "magpie_keepalive";

    private static AudioTrack track;
    private static MediaPlayer player;
    private static Thread streamThread;
    private static volatile boolean streamFeeding;
    private static MediaSession session;
    private static AudioManager am;
    private static Handler handler;
    private static AudioManager.AudioPlaybackCallback playbackCb;
    private static Runnable pollRunnable;
    private static volatile boolean running;
    private static volatile boolean yielding;

    private static volatile long lastCbAt = 0;
    private static volatile List<AudioPlaybackConfiguration> lastConfigs;
    private static volatile boolean verifying;

    private SilentAudio() {
    }

    static synchronized void start(Context ctx) {
        if (running) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        try {
            initTrack(app);
            initSession(app);
            postMediaNotification(app);
            am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            running = true;
            yielding = false;
            verifying = false;
            handler = new Handler(Looper.getMainLooper());

            // API 26+：监听别的应用是否在放 MEDIA/GAME（按 uid 排除自己；uid 拿不到就跳过）
            if (Build.VERSION.SDK_INT >= 26 && am != null) {
                playbackCb = new AudioManager.AudioPlaybackCallback() {
                    @Override
                    public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                        lastConfigs = configs;
                        long now = System.currentTimeMillis();
                        if (now - lastCbAt < 300) {
                            return; // (c) 300ms 节流，防抖
                        }
                        lastCbAt = now;
                        onOthersMaybePlaying(othersPlaying(configs) || inCall());
                    }
                };
                am.registerAudioPlaybackCallback(playbackCb, handler);
            }

            // 5 秒轻量轮询：主要感知通话（回调不一定会触发）+ 兜底复查。不做音乐判断以免自激。
            pollRunnable = new Runnable() {
                @Override
                public void run() {
                    if (!running) {
                        return;
                    }
                    onOthersMaybePlaying(inCall());
                    if (handler != null) {
                        handler.postDelayed(this, 5000);
                    }
                }
            };
            handler.postDelayed(pollRunnable, 5000);

            onOthersMaybePlaying(inCall());
            Log.i(TAG, "静音音频保活已启动");
        } catch (Throwable t) {
            Log.w(TAG, "启动静音音频保活失败：" + t);
            stop(app);
        }
    }

    static synchronized void stop(Context ctx) {
        running = false;
        streamFeeding = false;
        verifying = false;
        try {
            if (handler != null) {
                if (pollRunnable != null) {
                    handler.removeCallbacks(pollRunnable);
                }
                if (playbackCb != null && am != null && Build.VERSION.SDK_INT >= 26) {
                    am.unregisterAudioPlaybackCallback(playbackCb);
                }
            }
        } catch (Throwable ignored) {
        }
        playbackCb = null;
        pollRunnable = null;
        try {
            if (player != null) {
                player.stop();
                player.release();
            }
        } catch (Throwable ignored) {
        }
        player = null;
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
            }
        } catch (Throwable ignored) {
        }
        session = null;
        try {
            if (track != null) {
                track.pause();
                track.flush();
                track.release();
            }
        } catch (Throwable ignored) {
        }
        track = null;
        try {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID);
            }
        } catch (Throwable ignored) {
        }
        streamThread = null;
        am = null;
        handler = null;
        yielding = false;
        Log.i(TAG, "静音音频保活已停止");
    }

    static boolean isRunning() {
        return running && (track != null || player != null);
    }

    /** 当前是否因为「别人在放音乐 / 在通话」而暂停（给 UI 显示状态）。 */
    static boolean isYielding() {
        return running && yielding;
    }

    // ------------------------------------------------------------------
    // 播放：多级降级链
    // ------------------------------------------------------------------

    private static void initTrack(Context app) {
        int min8 = AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        Log.i(TAG, "getMinBufferSize(8000 mono) = " + min8);

        AudioTrack t = tryStatic(8000);
        if (t != null) {
            track = t;
            Log.i(TAG, "AudioTrack 就绪：STATIC 8000");
            return;
        }
        t = tryStatic(44100);
        if (t != null) {
            track = t;
            Log.i(TAG, "AudioTrack 就绪：STATIC 44100");
            return;
        }
        t = tryStatic(48000);
        if (t != null) {
            track = t;
            Log.i(TAG, "AudioTrack 就绪：STATIC 48000");
            return;
        }
        t = tryStream(44100);
        if (t != null) {
            track = t;
            Log.i(TAG, "AudioTrack 就绪：STREAM 44100");
            return;
        }
        if (tryMediaPlayer(app)) {
            Log.i(TAG, "AudioTrack 全部失败，已改用 MediaPlayer + 静音 WAV");
            return;
        }
        throw new IllegalStateException("所有静音播放方式都失败了");
    }

    private static AudioTrack tryStatic(int rate) {
        AudioTrack t = null;
        try {
            int buf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (buf <= 0) {
                buf = 4096;
            }
            buf = Math.max(buf, 4096);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STATIC).build();
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "STATIC " + rate + " 未初始化，state=" + t.getState());
                t.release();
                return null;
            }
            short[] zeros = new short[buf / 2];
            int wrote = t.write(zeros, 0, zeros.length);
            if (wrote <= 0) {
                Log.w(TAG, "STATIC " + rate + " write 返回 " + wrote);
                t.release();
                return null;
            }
            t.setLoopPoints(0, zeros.length, -1);
            t.setVolume(0f);
            t.play();
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                Log.w(TAG, "STATIC " + rate + " play 后状态 " + t.getPlayState());
            }
            return t;
        } catch (Throwable e) {
            Log.w(TAG, "STATIC " + rate + " 抛异常：" + e);
            try {
                if (t != null) {
                    t.release();
                }
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private static AudioTrack tryStream(int rate) {
        AudioTrack t = null;
        try {
            int buf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (buf <= 0) {
                buf = 4096;
            }
            buf = Math.max(buf, 4096);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "STREAM " + rate + " 未初始化，state=" + t.getState());
                t.release();
                return null;
            }
            t.setVolume(0f);
            t.play();
            final AudioTrack ft = t;
            final short[] zeros = new short[Math.max(rate / 2, 256)]; // 0.5 秒静音
            streamFeeding = true;
            streamThread = new Thread(() -> {
                while (streamFeeding && running) {
                    try {
                        ft.write(zeros, 0, zeros.length);
                    } catch (Throwable e) {
                        break;
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }, "magpie-silence-stream");
            streamThread.setDaemon(true);
            streamThread.start();
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                Log.w(TAG, "STREAM " + rate + " play 后状态 " + t.getPlayState());
            }
            return t;
        } catch (Throwable e) {
            Log.w(TAG, "STREAM " + rate + " 抛异常：" + e);
            streamFeeding = false;
            try {
                if (t != null) {
                    t.release();
                }
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private static boolean tryMediaPlayer(Context app) {
        MediaPlayer mp = null;
        try {
            File wav = new File(app.getCacheDir(), "magpie-silence.wav");
            writeSilentWav(wav, 8000, 1);
            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            mp.setDataSource(wav.getAbsolutePath());
            mp.setLooping(true);
            mp.setVolume(0f, 0f);
            mp.prepare();
            mp.start();
            player = mp;
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "MediaPlayer 静音 WAV 失败：" + e);
            try {
                if (mp != null) {
                    mp.release();
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    /** 运行时生成 1 秒静音 WAV（44 字节 RIFF 头 + data 区全零）。 */
    private static void writeSilentWav(File f, int sampleRate, int seconds) throws IOException {
        int dataBytes = sampleRate * seconds * 2;
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(new byte[]{'R', 'I', 'F', 'F'});
            writeIntLE(o, 36 + dataBytes);
            o.write(new byte[]{'W', 'A', 'V', 'E'});
            o.write(new byte[]{'f', 'm', 't', ' '});
            writeIntLE(o, 16);
            writeShortLE(o, 1);
            writeShortLE(o, 1);
            writeIntLE(o, sampleRate);
            writeIntLE(o, sampleRate * 2);
            writeShortLE(o, 2);
            writeShortLE(o, 16);
            o.write(new byte[]{'d', 'a', 't', 'a'});
            writeIntLE(o, dataBytes);
            byte[] zeros = new byte[Math.min(dataBytes, 8192)];
            int left = dataBytes;
            while (left > 0) {
                int n = Math.min(left, zeros.length);
                o.write(zeros, 0, n);
                left -= n;
            }
        }
    }

    private static void writeIntLE(OutputStream o, int v) throws IOException {
        o.write(v & 0xff);
        o.write((v >> 8) & 0xff);
        o.write((v >> 16) & 0xff);
        o.write((v >> 24) & 0xff);
    }

    private static void writeShortLE(OutputStream o, int v) throws IOException {
        o.write(v & 0xff);
        o.write((v >> 8) & 0xff);
    }

    // ------------------------------------------------------------------
    // MediaSession + 通知
    // ------------------------------------------------------------------

    private static void initSession(Context app) {
        MediaSession ms = new MediaSession(app, "magpie-keepalive");
        try {
            ms.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        } catch (Throwable ignored) {
        }
        try {
            ms.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Magpie 后台运行中")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "静音保活")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "magpie")
                    .build());
        } catch (Throwable ignored) {
        }
        try {
            ms.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    applyYield(false);
                }

                @Override
                public void onPause() {
                    applyYield(true);
                }
            });
        } catch (Throwable ignored) {
        }
        setSessionState(ms, true);
        ms.setActive(true);
        session = ms;
    }

    /** 发一条 MediaStyle 常驻通知（普通通知，不是前台服务通知），通知栏才会出现媒体卡片。 */
    private static void postMediaNotification(Context app) {
        try {
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "静音保活",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, CHANNEL)
                    : new Notification.Builder(app);
            b.setSmallIcon(R.drawable.ic_shield_check)
                    .setContentTitle("Magpie 后台运行中")
                    .setContentText("静音保活已启用")
                    .setOngoing(true)
                    .setShowWhen(false)
                    .setVisibility(Notification.VISIBILITY_PUBLIC);
            if (session != null) {
                b.setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView());
            }
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "媒体通知发送失败：" + t);
        }
    }

    private static void setSessionState(MediaSession ms, boolean playing) {
        if (ms == null) {
            return;
        }
        try {
            ms.setPlaybackState(new PlaybackState.Builder()
                    .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            0, playing ? 1f : 0f)
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE)
                    .build());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 避让（防自激三重）
    // ------------------------------------------------------------------

    /** 判定「别人可能在放」：false 直接恢复；true 先暂停自己 400ms 再复查（防自己避自己）。 */
    private static void onOthersMaybePlaying(boolean maybe) {
        if (!maybe) {
            applyYield(false);
            return;
        }
        if (yielding || verifying || !running) {
            return;
        }
        pauseSelfOnly();
        verifying = true;
        if (handler != null) {
            handler.postDelayed(() -> {
                verifying = false;
                if (!running) {
                    return;
                }
                if (othersPlaying(lastConfigs) || inCall()) {
                    applyYield(true);   // 暂停后「别人」还在 → 真的是别人
                } else {
                    applyYield(false);  // 暂停后没人了 → 刚才就是我们自己 → 恢复
                }
            }, 400);
        }
    }

    /** 只暂停自己的轨，不改 yielding / 会话状态（供 400ms 复查用）。 */
    private static void pauseSelfOnly() {
        try {
            if (track != null) {
                track.pause();
            }
            if (player != null) {
                player.pause();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 该不该让出音频通道：true=暂停，false=恢复。始终强制到位（避免漏恢复）。 */
    private static synchronized void applyYield(boolean y) {
        if (!running) {
            return;
        }
        boolean changed = (y != yielding);
        yielding = y;
        try {
            if (track != null) {
                if (y) {
                    track.pause();
                } else {
                    track.play();
                }
            }
            if (player != null) {
                if (y) {
                    player.pause();
                } else {
                    player.start();
                }
            }
            setSessionState(session, !y);
        } catch (Throwable t) {
            Log.w(TAG, "applyYield: " + t);
        }
        if (changed) {
            Log.i(TAG, y ? "避让：暂停静音播放（检测到其它音乐/通话）" : "恢复静音播放");
        }
    }

    /** 拿不到客户端 uid 时返回 -1（未知）。 */
    private static int clientUid(AudioPlaybackConfiguration c) {
        try {
            Method m = AudioPlaybackConfiguration.class.getDeclaredMethod("getClientUid");
            m.setAccessible(true);
            return (Integer) m.invoke(c);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 拿不到活跃状态时当作不活跃（不避让）。 */
    private static boolean active(AudioPlaybackConfiguration c) {
        try {
            Method m = AudioPlaybackConfiguration.class.getDeclaredMethod("isActive");
            m.setAccessible(true);
            return (Boolean) m.invoke(c);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 别人（非本 uid）是否在放 MEDIA/GAME/UNKNOWN；uid 未知则跳过，绝不瞎猜成「别人」。 */
    private static boolean othersPlaying(List<AudioPlaybackConfiguration> configs) {
        if (configs == null) {
            return false;
        }
        int myUid = Process.myUid();
        for (AudioPlaybackConfiguration c : configs) {
            if (c == null || !active(c)) {
                continue;
            }
            AudioAttributes a = c.getAudioAttributes();
            if (a == null) {
                continue;
            }
            int u = a.getUsage();
            if (u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME
                    || u == AudioAttributes.USAGE_UNKNOWN) {
                int uid = clientUid(c);
                if (uid < 0) {
                    continue;               // 未知 → 跳过，不当作「别人在放」
                }
                if (uid == myUid) {
                    continue;               // 自己 → 跳过
                }
                return true;
            }
        }
        return false;
    }

    /** 通话/响铃/录音中：getMode() != MODE_NORMAL。 */
    private static boolean inCall() {
        try {
            AudioManager a = am;
            if (a == null) {
                return false;
            }
            int mode = a.getMode();
            return mode == AudioManager.MODE_IN_CALL
                    || mode == AudioManager.MODE_IN_COMMUNICATION
                    || mode == AudioManager.MODE_RINGTONE;
        } catch (Throwable t) {
            return false;
        }
    }
}
