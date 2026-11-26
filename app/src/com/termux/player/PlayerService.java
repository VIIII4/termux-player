package com.termux.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Termux Player — 共享 com.termux UID 的本地音乐播放前台服务。
 *
 * 功能:
 *  - MediaPlayer 播放(直接读 Termux $HOME 下的文件, 同 UID 无权限障碍)
 *  - MediaSession + MediaStyle 通知(锁屏/通知栏/控制中心卡片, 封面, 进度, 按键)
 *  - 音频焦点(来电/其他应用闪避)
 *  - 127.0.0.1:8430 JSON 控制接口, 供 Termux 里的 `m` CLI 使用
 */
public class PlayerService extends Service {

    static final int PORT = 8430;
    static final String CHANNEL_ID = "termux_player";
    static final String ACTION_START = "com.termux.player.START";
    static final String ACTION_TOGGLE = "com.termux.player.TOGGLE";
    static final String ACTION_PAUSE = "com.termux.player.PAUSE";
    static final String ACTION_NEXT = "com.termux.player.NEXT";
    static final String ACTION_PREV = "com.termux.player.PREV";
    static final String ACTION_STOP = "com.termux.player.STOP";

    MediaPlayer mp;
    MediaSession session;
    AudioManager am;
    NotificationManager nm;
    volatile ServerSocket server;
    volatile boolean running;

    final ArrayList<String> queue = new ArrayList<String>();
    int index = -1;
    String curFile = "", title = "", artist = "", album = "";
    Bitmap art;
    float vol = 1.0f;
    boolean pausedByFocus = false;
    boolean ducked = false;
    AudioFocusRequest focusReq;

    final Handler main = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------------ life

    @Override
    public void onCreate() {
        super.onCreate();
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Termux Player",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        session = new MediaSession(this, "TermuxPlayer");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onStop() { stopPlayback(); }
        });
        session.setActive(true);

        initMediaPlayer();
        startServer();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        goForeground();
        if (a == null || ACTION_START.equals(a)) {
            updateSessionState();
            notifyUpdate();
        } else if (ACTION_TOGGLE.equals(a)) {
            if (isPlaying()) pause(); else play();
        } else if (ACTION_PAUSE.equals(a)) {
            pause();
        } else if (ACTION_NEXT.equals(a)) {
            next();
        } else if (ACTION_PREV.equals(a)) {
            prev();
        } else if (ACTION_STOP.equals(a)) {
            stopPlayback();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        abandonFocus();
        if (session != null) { session.setActive(false); session.release(); }
        if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ------------------------------------------------------------------ player core

    void initMediaPlayer() {
        mp = new MediaPlayer();
        mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer p) {
                requestFocus();
                p.start();
                applyVolume();
                updateSessionState();
                notifyUpdate();
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer p) { onTrackComplete(); }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer p, int what, int extra) {
                next();
                return true;
            }
        });
    }

    boolean prepared() { return mp != null && index >= 0; }

    boolean isPlaying() { return prepared() && mp.isPlaying(); }

    void playAt(int i) {
        String f;
        synchronized (queue) {
            if (i < 0 || i >= queue.size()) { onQueueEnd(); return; }
            index = i;
            f = queue.get(i);
        }
        curFile = f;
        title = new java.io.File(f).getName();
        artist = ""; album = ""; art = null;
        updateMetadata();
        notifyUpdate();
        loadMetaAsync(f, i);
        try {
            mp.reset();
            mp.setDataSource(f);
            mp.prepareAsync();
        } catch (Exception e) {
            next();
        }
    }

    void play() {
        if (!prepared()) {
            synchronized (queue) { if (!queue.isEmpty()) playAt(Math.max(index, 0)); }
            return;
        }
        requestFocus();
        mp.start();
        updateSessionState();
        notifyUpdate();
    }

    void pause() {
        if (!prepared()) return;
        if (mp.isPlaying()) mp.pause();
        abandonFocus();
        updateSessionState();
        notifyUpdate();
    }

    void next() { playAt(index + 1); }

    void prev() {
        if (prepared() && mp.getCurrentPosition() > 3000) { seekTo(0); return; }
        playAt(index - 1);
    }

    void seekTo(int ms) {
        if (!prepared()) return;
        int dur = mp.getDuration();
        if (dur > 0) ms = Math.max(0, Math.min(ms, dur));
        try { mp.seekTo(ms); } catch (Exception ignored) {}
        updateSessionState();
        notifyUpdate();
    }

    void onTrackComplete() {
        if (index + 1 < queue.size()) next();
        else onQueueEnd();
    }

    /** 队列播完: 停在 0 位置, 保持服务存活(暂停态)。 */
    void onQueueEnd() {
        if (prepared()) { try { mp.seekTo(0); } catch (Exception ignored) {} }
        updateSessionState();
        notifyUpdate();
    }

    void stopPlayback() {
        abandonFocus();
        try { if (mp != null) { mp.stop(); mp.reset(); } } catch (Exception ignored) {}
        index = -1;
        curFile = ""; title = ""; artist = ""; album = ""; art = null;
        if (session != null) session.setActive(false);
        updateMetadata();
        stopForeground(true);
        nm.cancel(1);
        stopSelf();
    }

    void applyVolume() {
        if (mp != null) {
            float v = ducked ? vol * 0.2f : vol;
            try { mp.setVolume(v, v); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ metadata / session

    void updateSessionState() {
        boolean playing = isPlaying();
        long pos = 0;
        if (prepared()) { try { pos = mp.getCurrentPosition(); } catch (Exception ignored) {} }
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_STOP)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        pos, playing ? 1.0f : 0.0f)
                .build());
        session.setActive(true);
    }

    void updateMetadata() {
        MediaMetadata.Builder b = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration());
        if (art != null) b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(b.build());
    }

    long duration() {
        if (!prepared()) return 0;
        try { return mp.getDuration(); } catch (Exception e) { return 0; }
    }

    void loadMetaAsync(final String file, final int forIndex) {
        new Thread(new Runnable() { @Override public void run() {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            String t = null, a = null, al = null;
            byte[] pic = null;
            try {
                r.setDataSource(file);
                t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                al = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                pic = r.getEmbeddedPicture();
            } catch (Exception ignored) {
            } finally {
                try { r.release(); } catch (Exception ignored) {}
            }
            final String ft = t, fa = a, fal = al;
            final Bitmap bm = decodeArt(pic);
            main.post(new Runnable() { @Override public void run() {
                if (forIndex != index || !file.equals(curFile)) return;
                if (ft != null && !ft.isEmpty()) title = ft;
                if (fa != null) artist = fa;
                if (fal != null) album = fal;
                if (bm != null) art = bm;
                updateMetadata();
                notifyUpdate();
            }});
        }}).start();
    }

    static Bitmap decodeArt(byte[] data) {
        if (data == null || data.length == 0) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (o.outWidth / (sample * 2) >= 256 && o.outHeight / (sample * 2) >= 256) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ notification

    void notifyUpdate() {
        try { nm.notify(1, buildNotification()); } catch (Exception ignored) {}
    }

    void goForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(1, n);
        }
    }

    Notification buildNotification() {
        boolean playing = isPlaying();
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title.isEmpty() ? "Termux Player" : title)
                .setContentText(artist)
                .setSmallIcon(R.drawable.ic_stat_note)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(activityPI())
                .setDeleteIntent(servicePI(ACTION_STOP, 10))
                .addAction(android.R.drawable.ic_media_previous, "Previous", servicePI(ACTION_PREV, 1))
                .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "Pause" : "Play", servicePI(ACTION_TOGGLE, 2))
                .addAction(android.R.drawable.ic_media_next, "Next", servicePI(ACTION_NEXT, 3))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        if (art != null) b.setLargeIcon(art);
        return b.build();
    }

    PendingIntent servicePI(String action, int code) {
        Intent i = new Intent(this, PlayerService.class).setAction(action);
        return PendingIntent.getForegroundService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    PendingIntent activityPI() {
        Intent i = new Intent(this, MainActivity.class);
        return PendingIntent.getActivity(this, 5, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    // ------------------------------------------------------------------ audio focus

    void requestFocus() {
        if (focusReq == null) {
            focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA).build())
                    .setOnAudioFocusChangeListener(new AudioManager.OnAudioFocusChangeListener() {
                        @Override public void onAudioFocusChange(final int change) {
                            main.post(new Runnable() { @Override public void run() {
                                onFocusChange(change);
                            }});
                        }
                    })
                    .build();
        }
        am.requestAudioFocus(focusReq);
    }

    void abandonFocus() {
        if (focusReq != null) am.abandonAudioFocusRequest(focusReq);
    }

    void onFocusChange(int change) {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                pausedByFocus = false;
                pause();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (isPlaying()) pausedByFocus = true;
                pause();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                ducked = true;
                applyVolume();
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                ducked = false;
                applyVolume();
                if (pausedByFocus) { pausedByFocus = false; play(); }
                break;
        }
    }

    // ------------------------------------------------------------------ HTTP control server

    void startServer() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() { @Override public void run() {
            try {
                server = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
            } catch (IOException e) {
                running = false;
                return;
            }
            while (running) {
                try {
                    final Socket sock = server.accept();
                    new Thread(new Runnable() { @Override public void run() { handle(sock); }}).start();
                } catch (IOException e) {
                    break;
                }
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (!any && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    void handle(Socket sock) {
        try {
            sock.setSoTimeout(10000);
            InputStream in = sock.getInputStream();
            String req = readLine(in);
            if (req == null) { close(sock); return; }
            String[] parts = req.trim().split("\\s+");
            if (parts.length < 2) { close(sock); return; }
            String method = parts[0], path = parts[1];
            int len = 0;
            String h;
            while ((h = readLine(in)) != null) {
                if (h.isEmpty()) break;
                int ci = h.indexOf(':');
                if (ci > 0 && h.substring(0, ci).trim().equalsIgnoreCase("Content-Length"))
                    len = Integer.parseInt(h.substring(ci + 1).trim());
            }
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(body, off, len - off);
                if (r < 0) break;
                off += r;
            }
            String resp;
            if ("GET".equals(method) && path.startsWith("/state")) {
                resp = stateJson();
            } else if ("POST".equals(method) && path.startsWith("/cmd")) {
                resp = cmdJson(new String(body, 0, off, StandardCharsets.UTF_8));
            } else {
                resp = "{\"ok\":false,\"error\":\"bad request\"}";
            }
            byte[] rb = resp.getBytes(StandardCharsets.UTF_8);
            OutputStream out = sock.getOutputStream();
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + rb.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(rb);
            out.flush();
            close(sock);
        } catch (Exception e) {
            close(sock);
        }
    }

    static void close(Socket s) { try { s.close(); } catch (IOException ignored) {} }

    String stateJson() {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] out = new String[1];
        main.post(new Runnable() { @Override public void run() {
            out[0] = buildState();
            latch.countDown();
        }});
        try { latch.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return out[0] != null ? out[0] : "{\"ok\":false,\"error\":\"timeout\"}";
    }

    String buildState() {
        boolean playing = isPlaying();
        long pos = 0;
        if (prepared()) { try { pos = mp.getCurrentPosition(); } catch (Exception ignored) {} }
        int qn;
        synchronized (queue) { qn = queue.size(); }
        return "{\"ok\":true,\"playing\":" + playing
                + ",\"index\":" + index
                + ",\"queue_n\":" + qn
                + ",\"pos\":" + pos
                + ",\"dur\":" + duration()
                + ",\"vol\":" + vol
                + ",\"title\":" + jsonStr(title)
                + ",\"artist\":" + jsonStr(artist)
                + ",\"album\":" + jsonStr(album)
                + ",\"file\":" + jsonStr(curFile)
                + ",\"notif\":" + nm.areNotificationsEnabled()
                + "}";
    }

    String cmdJson(String body) {
        final Map<String, Object> cmd;
        try {
            Object parsed = new Json(body).parse();
            if (!(parsed instanceof Map)) return err("bad json");
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) parsed;
            cmd = m;
        } catch (Exception e) {
            return err("bad json: " + e.getMessage());
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] out = new String[1];
        main.post(new Runnable() { @Override public void run() {
            out[0] = exec(cmd);
            latch.countDown();
        }});
        try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return out[0] != null ? out[0] : "{\"ok\":false,\"error\":\"timeout\"}";
    }

    String exec(Map<String, Object> cmd) {
        Object cobj = cmd.get("cmd");
        String c = cobj == null ? "" : String.valueOf(cobj);
        try {
            if ("ping".equals(c)) {
                // no-op
            } else if ("queue".equals(c)) {
                List<String> files = stringList(cmd.get("files"));
                int idx = toInt(cmd.get("index"), 0);
                if (files.isEmpty()) return err("empty queue");
                synchronized (queue) { queue.clear(); queue.addAll(files); }
                playAt(Math.max(0, Math.min(idx, files.size() - 1)));
            } else if ("play".equals(c)) {
                Object f = cmd.get("file");
                if (f == null || String.valueOf(f).isEmpty()) return err("no file");
                synchronized (queue) { queue.clear(); queue.add(String.valueOf(f)); }
                playAt(0);
            } else if ("enqueue".equals(c)) {
                List<String> files = stringList(cmd.get("files"));
                Object f = cmd.get("file");
                if (files.isEmpty() && f != null && !String.valueOf(f).isEmpty())
                    files.add(String.valueOf(f));
                if (files.isEmpty()) return err("nothing to enqueue");
                synchronized (queue) { queue.addAll(files); }
                if (index < 0) playAt(0);
            } else if ("toggle".equals(c)) {
                if (isPlaying()) pause(); else play();
            } else if ("pause".equals(c)) {
                pause();
            } else if ("resume".equals(c)) {
                play();
            } else if ("next".equals(c)) {
                next();
            } else if ("prev".equals(c)) {
                prev();
            } else if ("stop".equals(c)) {
                stopPlayback();
            } else if ("seek".equals(c)) {
                if (!prepared()) return err("nothing playing");
                int pos;
                if (cmd.get("pos") != null) {
                    pos = toInt(cmd.get("pos"), 0);
                } else if (cmd.get("pct") != null) {
                    pos = (int) (duration() * toDouble(cmd.get("pct"), 0));
                } else {
                    return err("seek needs pos or pct");
                }
                seekTo(pos);
            } else if ("vol".equals(c)) {
                vol = (float) toDouble(cmd.get("vol"), 1.0);
                if (vol < 0f) vol = 0f;
                if (vol > 1f) vol = 1f;
                applyVolume();
            } else {
                return err("unknown cmd: " + c);
            }
            return "{\"ok\":true}";
        } catch (Exception e) {
            return err(String.valueOf(e));
        }
    }

    static String err(String s) { return "{\"ok\":false,\"error\":" + jsonStr(s) + "}"; }

    static int toInt(Object o, int dflt) { return o instanceof Number ? ((Number) o).intValue() : dflt; }

    static double toDouble(Object o, double dflt) { return o instanceof Number ? ((Number) o).doubleValue() : dflt; }

    static List<String> stringList(Object o) {
        List<String> out = new ArrayList<String>();
        if (o instanceof List) {
            for (Object x : (List<?>) o) if (x != null && !String.valueOf(x).isEmpty()) out.add(String.valueOf(x));
        }
        return out;
    }

    static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    // ------------------------------------------------------------------ tiny JSON parser

    static final class Json {
        int pos;
        final String s;
        Json(String s) { this.s = s == null ? "" : s; }

        Object parse() {
            skip();
            Object v = value();
            return v;
        }

        void skip() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }

        Object value() {
            skip();
            if (pos >= s.length()) throw err();
            char c = s.charAt(pos);
            switch (c) {
                case '{': return obj();
                case '[': return arr();
                case '"': return str();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return num();
            }
        }

        void expect(String w) {
            if (!s.startsWith(w, pos)) throw err();
            pos += w.length();
        }

        Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            pos++;
            skip();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
            while (true) {
                skip();
                String k = str();
                skip();
                if (pos >= s.length() || s.charAt(pos) != ':') throw err();
                pos++;
                Object v = value();
                m.put(k, v);
                skip();
                if (pos >= s.length()) throw err();
                char c2 = s.charAt(pos);
                pos++;
                if (c2 == ',') continue;
                if (c2 == '}') return m;
                throw err();
            }
        }

        List<Object> arr() {
            List<Object> l = new ArrayList<Object>();
            pos++;
            skip();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return l; }
            while (true) {
                l.add(value());
                skip();
                if (pos >= s.length()) throw err();
                char c2 = s.charAt(pos);
                pos++;
                if (c2 == ',') continue;
                if (c2 == ']') return l;
                throw err();
            }
        }

        String str() {
            StringBuilder b = new StringBuilder();
            pos++;
            while (true) {
                if (pos >= s.length()) throw err();
                char c = s.charAt(pos++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw err();
                    char e = s.charAt(pos++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 't': b.append('\t'); break;
                        case 'r': b.append('\r'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'u':
                            b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: b.append(e);
                    }
                } else {
                    b.append(c);
                }
            }
        }

        Double num() {
            int st = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            if (pos == st) throw err();
            return Double.parseDouble(s.substring(st, pos));
        }

        RuntimeException err() { return new IllegalArgumentException("json parse error at " + pos); }
    }
}
