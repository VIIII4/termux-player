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
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Termux Player — 共享 com.termux UID 的本地音乐播放前台服务。
 *
 * v0.2:
 *  - 播放列表持久化: ~/.config/termux-player/playlist.json
 *    {files:[...], index, pos(ms), shuffle, repeat(off|all|one)}
 *    服务启动自动恢复到上次位置(暂停态); 切歌/暂停/seek/停止时落盘, 播放中每30s落盘一次
 *  - 随机模式(不重复轮抽 + 历史回退) / 循环模式(单曲/全部)
 *  - reload 命令: 重新读取被 vim 编辑过的 playlist.json
 *  - transient 临时播放不落盘(m play)
 *
 *  127.0.0.1:8430 JSON 控制接口(GET /state, POST /cmd), 供 Termux 的 `m` CLI 使用
 */
public class PlayerService extends Service {

    static final int PORT = 8430;
    static final String CHANNEL_ID = "termux_player";
    static final String PLIST = "/data/data/com.termux/files/home/.config/termux-player/playlist.json";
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

    // v0.2: playlist / modes
    boolean shuffle = false;            // 随机模式
    String repeat = "off";              // off | all | one
    boolean persistent = true;          // 当前队列是否落盘(transient 临时播放为 false)
    boolean autoStart = true;           // onPrepared 时是否自动开播(恢复场景为 false)
    long pendingSeek = -1;              // 恢复位置
    final HashSet<Integer> played = new HashSet<Integer>();   // 随机模式已播集合
    final ArrayList<Integer> history = new ArrayList<Integer>(); // 随机模式回退历史
    final Random rand = new Random();
    int skipStreak = 0;   // 连续失败曲目计数(保险丝, 防大面积跳歌)
    final ExecutorService saveExec = Executors.newSingleThreadExecutor();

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
            @Override public void onSkipToNext() { next(false); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onStop() { stopPlayback(); }
        });
        session.setActive(true);

        initMediaPlayer();
        startServer();
        loadPlaylist(null, -1);   // 启动即恢复上次播放位置(暂停态)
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
            next(false);
        } else if (ACTION_PREV.equals(a)) {
            prev();
        } else if (ACTION_STOP.equals(a)) {
            stopPlayback();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        savePlaylist();
        running = false;
        stopSaveLoop();
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        abandonFocus();
        if (session != null) { session.setActive(false); session.release(); }
        if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
        saveExec.shutdown();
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
                skipStreak = 0;
                if (pendingSeek > 0) {
                    int dur = p.getDuration();
                    int target = (int) Math.min(pendingSeek, dur > 0 ? dur : pendingSeek);
                    try { p.seekTo(target); } catch (Exception ignored) {}
                    pendingSeek = -1;
                }
                if (autoStart) {
                    requestFocus();
                    p.start();
                    applyVolume();
                    startSaveLoop();
                }
                updateSessionState();
                notifyUpdate();
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer p) { next(true); }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer p, int what, int extra) {
                skipStreak++;
                if (skipStreak > 10) onQueueEnd(); else next(false);
                return true;
            }
        });
    }

    boolean prepared() { return mp != null && index >= 0; }

    boolean isPlaying() { return prepared() && mp.isPlaying(); }

    void playAt(int i) { playAt(i, true); }

    void playAt(int i, boolean autoplay) {
        String f;
        synchronized (queue) {
            if (i < 0 || i >= queue.size()) { onQueueEnd(); return; }
            index = i;
            f = queue.get(i);
        }
        autoStart = autoplay;
        curFile = f;
        title = stripExt(new File(f).getName());
        artist = ""; album = ""; art = null;
        played.add(Integer.valueOf(i));
        if (history.isEmpty() || history.get(history.size() - 1).intValue() != i) history.add(Integer.valueOf(i));
        if (history.size() > 300) history.remove(0);
        updateMetadata();
        notifyUpdate();
        loadMetaAsync(f, i);
        try {
            mp.reset();
            mp.setDataSource(f);
            mp.prepareAsync();
        } catch (Exception e) {
            skipStreak++;
            if (skipStreak > 10) onQueueEnd(); else next(false);
        }
        savePlaylist();
    }

    void play() {
        if (!prepared()) {
            synchronized (queue) {
                if (queue.isEmpty()) return;
                playAt(Math.max(index, 0));
            }
            return;
        }
        requestFocus();
        try { mp.start(); } catch (Exception e) { updateSessionState(); notifyUpdate(); return; }
        startSaveLoop();
        updateSessionState();
        notifyUpdate();
    }

    void pause() {
        if (!prepared()) return;
        if (mp.isPlaying()) mp.pause();
        abandonFocus();
        stopSaveLoop();
        savePlaylist();
        updateSessionState();
        notifyUpdate();
    }

    /** manual=true 来自用户操作, false 来自自动播完。 */
    void next(boolean auto) {
        int n;
        synchronized (queue) { n = queue.size(); }
        if (n == 0) return;
        if (auto && "one".equals(repeat)) { seekTo(0); play(); return; }
        int i;
        if (shuffle) {
            i = randomNext(n);
        } else {
            i = index + 1;
            if (i >= n) {
                if ("all".equals(repeat)) i = 0;
                else { onQueueEnd(); return; }
            }
        }
        playAt(i);
    }

    /** 随机模式: 优先抽未播过的; 一轮播完重新开始(避开当前曲)。调用方需持有 queue 锁语义。 */
    int randomNext(int n) {
        if (n == 1) return 0;
        ArrayList<Integer> cands = new ArrayList<Integer>();
        for (int i = 0; i < n; i++)
            if (i != index && !played.contains(Integer.valueOf(i))) cands.add(Integer.valueOf(i));
        if (cands.isEmpty())
            for (int i = 0; i < n; i++)
                if (i != index) cands.add(Integer.valueOf(i));
        if (cands.isEmpty()) return index;
        return cands.get(rand.nextInt(cands.size())).intValue();
    }

    void prev() {
        if (prepared() && mp.getCurrentPosition() > 3000) { seekTo(0); return; }
        synchronized (queue) {
            if (history.size() > 1) {
                history.remove(history.size() - 1);             // 弹出当前
                Integer back = history.remove(history.size() - 1);
                if (back != null && back.intValue() < queue.size()) { playAt(back.intValue()); return; }
            }
            if (index > 0) playAt(index - 1);
            else if (queue.size() > 0) playAt("all".equals(repeat) ? queue.size() - 1 : 0);
        }
    }

    void seekTo(int ms) {
        if (!prepared()) return;
        int dur = mp.getDuration();
        if (dur > 0) ms = Math.max(0, Math.min(ms, dur));
        try { mp.seekTo(ms); } catch (Exception ignored) {}
        savePlaylist();
        updateSessionState();
        notifyUpdate();
    }

    void onTrackComplete() { next(true); }

    /** 队列播完(repeat=off): 停在 0 位置, 服务保持存活。 */
    void onQueueEnd() {
        stopSaveLoop();
        if (prepared()) { try { mp.seekTo(0); } catch (Exception ignored) {} }
        savePlaylist();
        updateSessionState();
        notifyUpdate();
    }

    void stopPlayback() {
        savePlaylist();   // 先落盘再清理
        stopSaveLoop();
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
            if (pic == null || pic.length == 0) pic = folderCover(file);   // 回退: 目录内 cover.jpg 等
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

    /** 目录封面回退: cover/front/folder/album . jpg/jpeg/png/webp, 按此优先级。 */
    static final String[] COVER_BASES = {"cover", "front", "folder", "album"};
    static final String[] COVER_EXTS = {"jpg", "jpeg", "png", "webp"};

    static byte[] folderCover(String track) {
        try {
            File dir = new File(track).getParentFile();
            if (dir == null) return null;
            File[] fs = dir.listFiles();
            if (fs == null) return null;
            File best = null;
            int bestRank = Integer.MAX_VALUE;
            for (File f : fs) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase(Locale.ROOT);
                int dot = n.lastIndexOf('.');
                if (dot <= 0) continue;
                String base = n.substring(0, dot);
                String ext = n.substring(dot + 1);
                boolean extOk = false;
                for (String e : COVER_EXTS) if (e.equals(ext)) { extOk = true; break; }
                if (!extOk) continue;
                int rank = -1;
                for (int i = 0; i < COVER_BASES.length; i++)
                    if (COVER_BASES[i].equals(base)) { rank = i; break; }
                if (rank < 0 || rank >= bestRank) continue;
                bestRank = rank;
                best = f;
            }
            if (best == null) return null;
            return readFile(best);
        } catch (Exception e) {
            return null;
        }
    }

    static String stripExt(String n) {
        int d = n.lastIndexOf('.');
        return (d > 0) ? n.substring(0, d) : n;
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

    // ------------------------------------------------------------------ playlist persistence

    static byte[] readFile(File f) {
        try {
            FileInputStream fi = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = fi.read(buf)) > 0) bo.write(buf, 0, n);
            fi.close();
            return bo.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    static void writeTmpRename(StringBuilder sb) throws IOException {
        File f = new File(PLIST);
        File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        File tmp = new File(PLIST + ".tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        fo.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        fo.close();
        tmp.renameTo(f);
    }

    /**
     * 从 playlist.json 恢复。
     * @param preferFile 非 null 时优先定位到该文件(如 reload 时保持当前曲), preferPos 为其位置
     */
    @SuppressWarnings("unchecked")
    void loadPlaylist(String preferFile, long preferPos) {
        try {
            File f = new File(PLIST);
            if (!f.exists()) { updateSessionState(); return; }
            byte[] all = readFile(f);
            if (all == null) return;
            Object o = new Json(new String(all, StandardCharsets.UTF_8)).parse();
            if (!(o instanceof Map)) return;
            Map<String, Object> m = (Map<String, Object>) o;
            List<String> files = stringList(m.get("files"));
            if (files.isEmpty()) return;
            int idx = toInt(m.get("index"), 0);
            long pos = (long) toDouble(m.get("pos"), 0);
            if (preferFile != null && preferFile.length() > 0) {
                int pi = files.indexOf(preferFile);
                if (pi >= 0) { idx = pi; if (preferPos >= 0) pos = preferPos; }
            }
            idx = Math.max(0, Math.min(idx, files.size() - 1));
            shuffle = Boolean.TRUE.equals(m.get("shuffle"));
            Object rp = m.get("repeat");
            repeat = rp == null ? "off" : String.valueOf(rp);
            if (!"all".equals(repeat) && !"one".equals(repeat)) repeat = "off";
            synchronized (queue) { queue.clear(); queue.addAll(files); }
            persistent = true;
            played.clear();
            history.clear();
            autoStart = false;
            playAt(idx, false);
            pendingSeek = Math.max(0, pos);   // onPrepared 到来前设好(同为主线程, 无竞态)
            savePlaylist();
        } catch (Exception ignored) {}
    }

    /** 全量落盘: files/index/pos/shuffle/repeat。仅 persistent 队列且有效 index(避免 stop 后 onDestroy 覆盖进度)。 */
    void savePlaylist() {
        if (!persistent || index < 0) return;
        final List<String> files;
        final int idx;
        synchronized (queue) {
            if (queue.isEmpty()) return;
            files = new ArrayList<String>(queue);
            idx = index;
        }
        long p;
        if (prepared()) { try { p = mp.getCurrentPosition(); } catch (Exception e) { p = 0; } }
        else p = Math.max(0, pendingSeek);
        final long pos = p;
        final boolean sh = shuffle;
        final String rp = repeat;
        saveExec.execute(new Runnable() { @Override public void run() {
            try {
                StringBuilder sb = new StringBuilder("{\"files\":[");
                for (int i = 0; i < files.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(jsonStr(files.get(i)));
                }
                sb.append("],\"index\":").append(idx)
                  .append(",\"pos\":").append(pos)
                  .append(",\"shuffle\":").append(sh)
                  .append(",\"repeat\":").append(jsonStr(rp))
                  .append("}\n");
                writeTmpRename(sb);
            } catch (Exception ignored) {}
        }});
    }

    /** 临时播放时仅把 shuffle/repeat 合并进现有文件, 不动 files/index/pos。 */
    void savePrefs() {
        final boolean sh = shuffle;
        final String rp = repeat;
        saveExec.execute(new Runnable() { @Override public void run() {
            try {
                File f = new File(PLIST);
                if (!f.exists()) return;
                byte[] all = readFile(f);
                if (all == null) return;
                Object o = new Json(new String(all, StandardCharsets.UTF_8)).parse();
                if (!(o instanceof Map)) return;
                Map<String, Object> m = (Map<String, Object>) o;
                List<String> files = stringList(m.get("files"));
                StringBuilder sb = new StringBuilder("{\"files\":[");
                for (int i = 0; i < files.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(jsonStr(files.get(i)));
                }
                sb.append("],\"index\":").append(toInt(m.get("index"), 0))
                  .append(",\"pos\":").append((long) toDouble(m.get("pos"), 0))
                  .append(",\"shuffle\":").append(sh)
                  .append(",\"repeat\":").append(jsonStr(rp))
                  .append("}\n");
                writeTmpRename(sb);
            } catch (Exception ignored) {}
        }});
    }

    // 播放中定期落盘(记录进度)
    final Runnable saveTick = new Runnable() { @Override public void run() {
        if (isPlaying()) {
            savePlaylist();
            main.postDelayed(this, 30000);
        }
    }};

    void startSaveLoop() {
        main.removeCallbacks(saveTick);
        main.postDelayed(saveTick, 30000);
    }

    void stopSaveLoop() { main.removeCallbacks(saveTick); }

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
                + ",\"shuffle\":" + shuffle
                + ",\"repeat\":" + jsonStr(repeat)
                + ",\"title\":" + jsonStr(title)
                + ",\"artist\":" + jsonStr(artist)
                + ",\"album\":" + jsonStr(album)
                + ",\"art\":" + (art != null)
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
                persistent = !Boolean.TRUE.equals(cmd.get("transient"));
                played.clear();
                history.clear();
                playAt(Math.max(0, Math.min(idx, files.size() - 1)));
            } else if ("play".equals(c)) {
                Object f = cmd.get("file");
                if (f == null || String.valueOf(f).isEmpty()) return err("no file");
                synchronized (queue) { queue.clear(); queue.add(String.valueOf(f)); }
                persistent = !Boolean.TRUE.equals(cmd.get("transient"));
                played.clear();
                history.clear();
                playAt(0);
            } else if ("enqueue".equals(c)) {
                List<String> files = stringList(cmd.get("files"));
                Object f = cmd.get("file");
                if (files.isEmpty() && f != null && !String.valueOf(f).isEmpty())
                    files.add(String.valueOf(f));
                if (files.isEmpty()) return err("nothing to enqueue");
                synchronized (queue) { queue.addAll(files); }
                if (index < 0) { played.clear(); history.clear(); playAt(0); }
            } else if ("reload".equals(c)) {
                String prevFile = curFile;
                long prevPos = 0;
                boolean wasPlaying = isPlaying();
                if (prepared()) { try { prevPos = mp.getCurrentPosition(); } catch (Exception ignored) {} }
                loadPlaylist(prevFile, prevPos);
                if (wasPlaying && prepared()) play();
            } else if ("toggle".equals(c)) {
                if (isPlaying()) pause(); else play();
            } else if ("pause".equals(c)) {
                pause();
            } else if ("resume".equals(c)) {
                play();
            } else if ("next".equals(c)) {
                next(false);
            } else if ("prev".equals(c)) {
                prev();
            } else if ("stop".equals(c)) {
                stopPlayback();
            } else if ("shuffle".equals(c)) {
                Object on = cmd.get("on");
                shuffle = (on instanceof Boolean) ? ((Boolean) on).booleanValue() : !shuffle;
                if (shuffle) {
                    played.clear();
                    history.clear();
                    if (index >= 0) { played.add(Integer.valueOf(index)); history.add(Integer.valueOf(index)); }
                }
                if (persistent) savePlaylist(); else savePrefs();
                return "{\"ok\":true,\"shuffle\":" + shuffle + "}";
            } else if ("repeat".equals(c)) {
                Object mode = cmd.get("mode");
                String mm = mode == null ? "" : String.valueOf(mode);
                if ("off".equals(mm) || "all".equals(mm) || "one".equals(mm)) repeat = mm;
                else repeat = "off".equals(repeat) ? "all" : ("all".equals(repeat) ? "one" : "off");
                if (persistent) savePlaylist(); else savePrefs();
                return "{\"ok\":true,\"repeat\":" + jsonStr(repeat) + "}";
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
            return value();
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
