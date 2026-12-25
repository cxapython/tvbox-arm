package com.yingxia.tv.ui;

import static com.yingxia.tv.ui.TvStyle.*;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.datasource.*;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.exoplayer.*;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.*;
import com.yingxia.tv.*;
import com.yingxia.tv.core.*;
import com.yingxia.tv.data.*;
import java.io.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class PlayerActivity extends Activity {
  private static WeakReference<PlayerActivity> active = new WeakReference<>(null);

  public static PlayerActivity current() {
    return active.get();
  }

  private ExoPlayer player;
  private PlayerView view;
  private FrameLayout root;
  private JSONObject play;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private long resume = 0;
  private TextView title, subtitle;
  private MusicLyrics lyrics;
  private boolean seekingNext = false, released = false;
  private boolean resumeWhenForeground = true, foreground;
  private boolean recoveryScheduled, recoveringStall, progressErrorShown, errorVisible;
  private int operationGeneration;
  private Runnable retry;
  private final Set<String> failedLiveLines = new HashSet<>();
  private long liveBufferingSince, videoBufferingSince;
  private final Set<String> failedVideoLines = new HashSet<>();
  private int alternateAttempts;
  private AlertDialog sourceDialog;
  private boolean audioChoiceApplied, subtitleChoiceApplied;
  private final NextEpisodePrefetch<JSONObject> nextAhead = new NextEpisodePrefetch<>();
  private final ExecutorService nextResolver = Executors.newSingleThreadExecutor(r -> new Thread(r, "yingxia-next"));
  private PlaybackRecovery recovery = new PlaybackRecovery();
  private EpisodeSkip.Pass skipPass = new EpisodeSkip.Pass(java.util.Collections.emptyList());

  public static void open(Context context, JSONObject play) {
    if (play.optBoolean("music")) { MusicPlayerActivity.open(context, play); return; }
    try {
      File file = new File(context.getCacheDir(), "play-" + UUID.randomUUID() + ".json");
      try (FileOutputStream out = new FileOutputStream(file)) {
        out.write(play.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      context.startActivity(
          new Intent(context, PlayerActivity.class).putExtra("playFile", file.getAbsolutePath()));
    } catch (IOException e) {
      Toast.makeText(context, "无法准备播放", Toast.LENGTH_LONG).show();
    }
  }

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    active = new WeakReference<>(this);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    getWindow().getDecorView().setSystemUiVisibility(5894);
    try {
      File file = new File(getIntent().getStringExtra("playFile"));
      try (InputStream in = new FileInputStream(file);
          ByteArrayOutputStream out = new ByteArrayOutputStream()) {
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) != -1) out.write(b, 0, n);
        play = new JSONObject(out.toString("UTF-8"));
      }
      file.delete();
    } catch (Exception e) {
      android.util.Log.e("Yingxia.Player", "Cannot read playback request", e);
      Toast.makeText(this, "无法读取播放信息：" + Json.message(e), Toast.LENGTH_LONG).show();
      finish();
      return;
    }
    resume = saved == null ? play.optLong("position") : saved.getLong("position");
    build();
    start();
  }

  private void build() {
    root = new FrameLayout(this);
    root.setBackgroundColor(Color.BLACK);
    setContentView(root);
    view =
        (PlayerView)
            getLayoutInflater().inflate(com.yingxia.tv.R.layout.tv_player_view, root, false);
    bindSeekControlIcons();
    view.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
    view.setKeepContentOnPlayerReset(true);
    view.setControllerAutoShow(true);
    view.setControllerShowTimeoutMs(5000);
    view.setShowNextButton(true);
    view.setShowPreviousButton(true);
    // Subtitle and playback options are exposed through the custom action row below.
    view.setShowSubtitleButton(false);
    root.addView(view, new FrameLayout.LayoutParams(-1, -1));
    LinearLayout chrome = vertical(this);
    pad(chrome, 30, 18);
    chrome.setBackground(
        new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {0xc0000000, 0x00000000}));
    title = text(this, play.optString("name"), 25, TEXT);
    subtitle = text(this, play.optString("episode"), 15, SECONDARY);
    chrome.addView(title);
    chrome.addView(subtitle);
    FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
    root.addView(chrome, hp);
    LinearLayout actions = horizontal(this);
    pad(actions, 24, 10);
    spaced(actions, button(this, "返回", this::finish), 8);
    spaced(actions, button(this, play.optBoolean("live") ? "频道 / 线路" : "选集", this::episodes), 8);
    if (catalogVideo()) spaced(actions, button(this, "换源", this::changeSource), 8);
    spaced(actions, button(this, "音轨 / 字幕", this::tracks), 8);
    spaced(actions, button(this, "清晰度", this::qualities), 8);
    spaced(actions, button(this, "倍速", this::speed), 8);
    spaced(actions, button(this, "画面", this::aspect), 8);
    spaced(
        actions,
        button(
            this,
            "下载",
            () -> {
              OfflineService.add(this, play);
              Toast.makeText(this, "已加入下载", android.widget.Toast.LENGTH_SHORT).show();
            }),
        8);
    FrameLayout.LayoutParams ap = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
    ap.bottomMargin = dp(this, 100);
    HorizontalScrollView strip = rail(this, actions);
    root.addView(strip, ap);
    view.setControllerVisibilityListener(
        (PlayerView.ControllerVisibilityListener)
            visibility -> {
              chrome.setVisibility(visibility);
              strip.setVisibility(visibility);
            });
    view.requestFocus();
    if (play.optBoolean("music")) {
      ImageView cover = new ImageView(this);
      cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
      cover.setBackground(monogram(this, play.optString("name", "♫")));
      subtitle.setMaxLines(8);
      FrameLayout.LayoutParams cp =
          new FrameLayout.LayoutParams(dp(this, 250), dp(this, 250), Gravity.CENTER);
      root.addView(cover, 1, cp);
      Artwork.load(cover, play.optString("poster"), 250, 250);
      app()
          .io
          .execute(
              () -> {
                try {
                  MusicLyrics parsed = MusicLyrics.parse(new MusicClient().lyrics(play));
                  runOnUiThread(
                      () -> {
                        if (isFinishing()) return;
                        lyrics = parsed;
                        if (lyrics == null)
                          subtitle.setText(play.optString("artist") + " · 暂无歌词");
                        else updateLyrics();
                      });
                } catch (Exception error) {
                  android.util.Log.w("Yingxia.Player", "Cannot load lyrics", error);
                  runOnUiThread(
                      () -> {
                        if (!isFinishing()) subtitle.setText(play.optString("artist") + " · 歌词加载失败");
                      });
                }
              });
    }
  }

  private void bindSeekControlIcons() {
    for (boolean forward : new boolean[] {false, true}) {
      ImageView button = view.findViewById(PlayerControlIcons.viewId(forward));
      if (button == null) throw new IllegalStateException("播放控制栏缺少快进/快退按钮");
      button.setImageResource(PlayerControlIcons.resource(forward));
    }
  }

  private void updateLyrics() {
    if (!play.optBoolean("music") || lyrics == null || subtitle == null) return;
    String artist = play.optString("artist");
    if (!lyrics.synced) {
      List<String> all = new ArrayList<>();
      for (MusicLyrics.Line line : lyrics.lines) {
        all.add(line.text);
        if (line.translation != null && !line.translation.isEmpty()) all.add(line.translation);
      }
      subtitle.setText(artist + "\n" + String.join("\n", all));
      return;
    }
    int index = lyrics.indexAt(player == null ? resume : player.getCurrentPosition());
    if (index < 0) {
      subtitle.setText(artist + " · ♪");
      return;
    }
    MusicLyrics.Line line = lyrics.lines.get(index);
    subtitle.setText(
        artist
            + "\n"
            + line.text
            + (line.translation == null || line.translation.isEmpty()
                ? ""
                : "\n" + line.translation));
  }

  private YingxiaApp app() {
    return YingxiaApp.get();
  }

  private void start() {
    released = false;
    recovery = new PlaybackRecovery();
    operationGeneration++;
    if (player == null) createPlayer();
    loadCurrent();
  }

  /** The ExoPlayer lives for the whole activity; episodes, qualities and refreshed URLs replace only its item. */
  private void createPlayer() {
    DataSource.Factory network =
        () -> PlaybackHttp.factory(Json.headers(play.optJSONObject("header"))).createDataSource();
    DataSource.Factory upstream =
        () ->
            new PlaybackDataSource(
                new DefaultDataSource.Factory(this, network).createDataSource(),
                app().repository.settings.getBoolean("player.skipAds", true));
    CacheDataSource.Factory cached =
        new CacheDataSource.Factory()
            .setCache(OfflineService.cache(this))
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    DefaultLoadControl load =
        new DefaultLoadControl.Builder()
            .setBufferDurationsMs(10000, 40000, 1200, 2500)
            .setTargetBufferBytes(20 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build();
    player =
        new ExoPlayer.Builder(this)
            .setLoadControl(load)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(cached))
            .setSeekBackIncrementMs(seekMillis())
            .setSeekForwardIncrementMs(seekMillis())
            .build();
    view.setPlayer(player);
    player.setWakeMode(C.WAKE_MODE_NETWORK);
    player.setAudioAttributes(
        new AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(
                play.optBoolean("music") ? C.AUDIO_CONTENT_TYPE_MUSIC : C.AUDIO_CONTENT_TYPE_MOVIE)
            .build(),
        true);
    player.addListener(
        new Player.Listener() {
          @Override
          public void onPlayerError(PlaybackException error) {
            long position = player == null ? resume : Math.max(0, player.getCurrentPosition());
            if (!fallbackLive()) scheduleRecovery(error, position);
          }

          @Override public void onPlayWhenReadyChanged(boolean ready, int reason) {
            if (!ready && !released && !seekingNext && !recoveryScheduled) save();
          }

          @Override public void onTracksChanged(Tracks tracks) { restoreTrackChoices(); }

          @Override
          public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY && recoveringStall) cancelRecovery();
            if (play.optBoolean("live")) {
              liveBufferingSince = state == Player.STATE_BUFFERING ? SystemClock.elapsedRealtime() : 0;
            }
            if (state == Player.STATE_ENDED && !seekingNext) {
              if (play.optBoolean("live")) {
                if (!fallbackLive()) scheduleRecovery(new IOException("直播流已中断"), 0);
              } else { save(); next(); }
            }
          }
        });
  }

  private void loadCurrent() {
    videoBufferingSince = 0;
    recoveringStall = false;
    if (catalogVideo()) subtitle.setText(play.optString("episode") + " · "
        + Json.child(play, "site").optString("name") + " · " + Json.child(play, "episodeInfo").optString("flag"));
    try {
      MediaItem.Builder item =
          OfflineService.playbackItem(this, play).buildUpon()
              .setMediaMetadata(
                  new MediaMetadata.Builder()
                      .setTitle(play.optString("name"))
                      .setSubtitle(play.optString("episode"))
                      .build());
      List<MediaItem.SubtitleConfiguration> subs = new ArrayList<>();
      for (JSONObject s : Json.objects(Json.array(play.opt("subtitles")))) {
        String url = s.optString("url");
        if (!url.isEmpty())
          subs.add(
              new MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                  .setMimeType(
                      url.contains(".vtt")
                          ? MimeTypes.TEXT_VTT
                          : url.contains(".ass")
                              ? MimeTypes.TEXT_SSA
                              : MimeTypes.APPLICATION_SUBRIP)
                  .setLabel(s.optString("name", "字幕"))
                  .build());
      }
      item.setSubtitleConfigurations(subs);
      skipPass =
          new EpisodeSkip.Pass(
              play.optBoolean("live") || play.optBoolean("music")
                  ? java.util.Collections.emptyList()
                  : EpisodeSkip.parse(play.opt("skips")));
      player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
          .clearOverridesOfType(C.TRACK_TYPE_AUDIO).clearOverridesOfType(C.TRACK_TYPE_TEXT)
          .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, app().repository.settings.getBoolean("player.subtitleOff", false)).build());
      audioChoiceApplied = subtitleChoiceApplied = false;
      player.setMediaItem(item.build());
      long intro =
          play.optBoolean("live") || play.optBoolean("music")
              ? 0
              : app().repository.settings.getInt("intro", 0) * 1000L;
      player.seekTo(Math.max(resume, intro));
      player.prepare();
      player.setPlayWhenReady(foreground);
      handler.removeCallbacks(progress);
      handler.removeCallbacks(sourceSkip);
      handler.postDelayed(progress, 5000);
      handler.postDelayed(sourceSkip, 250);
    } catch (Exception e) {
      android.util.Log.e("Yingxia.Player", "Cannot load media item", e);
      Toast.makeText(this, "无法加载播放地址：" + Json.message(e), Toast.LENGTH_LONG).show();
      finish();
    }
  }

  private static boolean retryable(PlaybackException error) {
    int code = error.errorCode;
    return code >= PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        && code < PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED;
  }

  /** Every automatic attempt refreshes the catalog address through SpiderEngine.resume first. */
  private void scheduleRecovery(Exception failure, long position) {
    if (!foreground || released || recoveryScheduled || seekingNext || isFinishing()) return;
    boolean canRetry = !(failure instanceof PlaybackException) || retryable((PlaybackException) failure);
    PlaybackRecovery.Decision decision = recovery.afterFailure(canRetry, position / 1000.0);
    if ((decision == null || recovery.attempts() > 1) && fallbackVideo(position)) return;
    if (decision == null) {
      showPlaybackError(failure, position);
      return;
    }
    recoveryScheduled = true;
    Toast.makeText(
            this,
            "播放中断，" + decision.delayMillis / 1000
                + (play.optBoolean("music") || Json.child(play, "site").length() > 0
                    ? " 秒后自动刷新地址并重试（" : " 秒后自动重试（")
                + recovery.attempts() + "/3）",
            Toast.LENGTH_SHORT)
        .show();
    retry = () -> refreshAddress(position);
    handler.postDelayed(retry, decision.delayMillis);
  }

  private void refreshAddress(long position) {
    final int generation = operationGeneration;
    final JSONObject original = play;
    nextAhead.clear();
    app()
        .io
        .execute(
            () -> {
              try {
                JSONObject saved = Json.copy(original);
                saved.put("position", position).put("completed", false);
                JSONObject refreshed;
                if (original.optBoolean("music")) {
                  refreshed = new MusicClient().play(saved);
                } else if (Json.child(original, "site").length() > 0) {
                  refreshed = app().engine.resume(saved, false);
                } else {
                  refreshed = saved;
                }
                runOnUiThread(
                    () -> {
                      if (generation != operationGeneration || isFinishing()) return;
                      play = refreshed;
                      resume = position;
                      recoveryScheduled = false;
                      loadCurrent();
                    });
              } catch (Exception error) {
                android.util.Log.w("Yingxia.Player", "Playback address refresh failed", error);
                runOnUiThread(
                    () -> {
                      if (generation != operationGeneration || isFinishing()) return;
                      recoveryScheduled = false;
                      scheduleRecovery(error, position);
                    });
              }
            });
  }

  private void showPlaybackError(Exception failure, long position) {
    if (errorVisible || isFinishing()) return;
    errorVisible = true;
    String reason = failure instanceof PlaybackException
        ? ((PlaybackException) failure).getErrorCodeName() : Json.message(failure);
    new AlertDialog.Builder(this)
        .setTitle("暂时无法播放")
        .setOnDismissListener(dialog -> errorVisible = false)
        .setMessage(reason + "\n请手动重试，或选择其他线路。")
        .setPositiveButton(
            "重试",
            (dialog, which) -> {
              recovery = new PlaybackRecovery();
              failedVideoLines.clear();
              alternateAttempts = 0;
              if (catalogVideo()) { recoveryScheduled = true; refreshAddress(position); }
              else scheduleRecovery(failure, position);
            })
        .setNeutralButton(catalogVideo() ? "换源 / 选集" : "选集", (dialog, which) -> {
          if (!catalogVideo()) episodes();
          else new AlertDialog.Builder(this).setItems(new String[]{"其他片源", "本源选集"},
              (d, i) -> { if (i == 0) changeSource(); else episodes(); }).show();
        })
        .setNegativeButton("返回", (dialog, which) -> finish())
        .show();
  }

  private void cancelRecovery() {
    recoveringStall = false;
    if (recoveryScheduled) operationGeneration++;
    if (retry != null) handler.removeCallbacks(retry);
    recoveryScheduled = false;
  }

  private final Runnable progress =
      new Runnable() {
        @Override
        public void run() {
          if (released || player == null) return;
          if (player.isPlaying()) save(false);
          prefetchNext();
          long duration = player.getDuration(),
              outro = app().repository.settings.getInt("outro", 0) * 1000L;
          if (!play.optBoolean("live")
              && !play.optBoolean("music")
              && player.isPlaying() && outro > 0
              && duration > 0
              && player.getCurrentPosition() > duration - outro
              && !seekingNext) next();
          handler.postDelayed(this, 5000);
        }
      };

  private final Runnable sourceSkip =
      new Runnable() {
        @Override
        public void run() {
          if (released || player == null) return;
          long duration = player.getDuration();
          if (play.optBoolean("live") && liveBufferingSince > 0
              && SystemClock.elapsedRealtime() - liveBufferingSince >= 20_000
              && !recoveryScheduled && !seekingNext) {
            liveBufferingSince = SystemClock.elapsedRealtime();
            if (!fallbackLive()) scheduleRecovery(new IOException("直播缓冲超时"), 0);
          }
          if (!errorVisible && catalogVideo() && player.getPlaybackState() == Player.STATE_BUFFERING
              && player.getPlayWhenReady() && !recoveryScheduled && !seekingNext) {
            long now = SystemClock.elapsedRealtime();
            if (videoBufferingSince == 0) videoBufferingSince = now;
            if (now - videoBufferingSince >= 20_000) {
              videoBufferingSince = now;
              recoveringStall = true;
              scheduleRecovery(new IOException("点播缓冲超时"), player.getCurrentPosition());
            }
          } else videoBufferingSince = 0;
          updateLyrics();
          Double target =
              skipPass.target(
                  player.getCurrentPosition() / 1000.0, duration / 1000.0, player.isPlaying());
          if (target != null) {
            if (duration > 0 && target >= duration / 1000.0 - 0.1) {
              if (!next()) player.seekTo((long) (target * 1000));
            } else {
              player.seekTo((long) (target * 1000));
            }
          }
          handler.postDelayed(this, 250);
        }
      };

  private void save() { save(true); }

  private void save(boolean flush) {
    if (player == null || play.optBoolean("live")) return;
    try {
      app().repository.videoProgress(play, player.getCurrentPosition(), Math.max(0, player.getDuration()),
          flush, () -> runOnUiThread(this::saveFailed));
    } catch (RuntimeException error) {
      android.util.Log.e("Yingxia.Player", "Cannot persist playback progress", error);
      saveFailed();
    }
  }

  private void saveFailed() {
    if (released || progressErrorShown) return;
    progressErrorShown = true;
    Toast.makeText(this, "播放进度保存失败", Toast.LENGTH_LONG).show();
  }

  private boolean catalogVideo() {
    return !play.optBoolean("live") && !play.optBoolean("music") && !play.optBoolean("complete")
        && play.has("episodeInfo") && play.has("video") && play.has("site");
  }

  private void episodes() {
    if (play.optBoolean("live")) { liveMenu(); return; }
    List<JSONObject> episodes = Json.objects(Json.array(play.opt("episodes")));
    if (episodes.isEmpty()) {
      Toast.makeText(this, "没有其他集数", Toast.LENGTH_SHORT).show();
      return;
    }
    save();
    JSONObject history = app().repository.history(play.optString("historyId"));
    JSONObject current = Json.child(play, "episodeInfo");
    String[] labels = new String[episodes.size()];
    int selected = 0;
    for (int i = 0; i < labels.length; i++) {
      JSONObject e = episodes.get(i);
      if (e.optString("id").equals(current.optString("id"))) selected = i;
      labels[i] = e.optString("flag") + " · " + PlaybackHistory.label(history, e);
    }
    new AlertDialog.Builder(this).setTitle("选集 / 切换线路")
        .setSingleChoiceItems(labels, selected, (d, i) -> { d.dismiss(); switchTo(episodes.get(i)); })
        .setNegativeButton("取消", null).show();
  }

  private boolean next() {
    if (play.optBoolean("live")) return switchLiveNeighbor(1);
    if (seekingNext) return true;
    JSONObject episode = EpisodePlaylist.next(play);
    if (episode == null) return false;
    switchTo(episode);
    return true;
  }

  private void switchTo(JSONObject episode) {
    JSONObject current = Json.child(play, "episodeInfo");
    boolean same = VideoMatch.sameEpisode(current, episode, Json.objects(Json.array(play.opt("episodes"))));
    long position = same ? player.getCurrentPosition() : PlaybackHistory.position(
        app().repository.history(play.optString("historyId")), episode);
    changeEpisode(Json.child(play, "site"), Json.child(play, "video"), episode, position, false);
  }

  private boolean fallbackVideo(long position) {
    if (!catalogVideo() || alternateAttempts >= 2) return false;
    JSONObject current = Json.child(play, "episodeInfo");
    failedVideoLines.add(current.optString("flag"));
    JSONObject alt = VideoMatch.alternate(current, Json.objects(Json.array(play.opt("episodes"))), failedVideoLines);
    if (alt == null) return false;
    alternateAttempts++;
    Toast.makeText(this, "尝试同集备用线路 · " + alt.optString("flag"), Toast.LENGTH_SHORT).show();
    changeEpisode(Json.child(play, "site"), Json.child(play, "video"), alt, position, true);
    return true;
  }

  private void changeEpisode(JSONObject site, JSONObject video, JSONObject episode, long position,
      boolean automatic) {
    if (seekingNext || released) return;
    save();
    cancelRecovery();
    if (!automatic) { failedVideoLines.clear(); alternateAttempts = 0; }
    seekingNext = true;
    int generation = ++operationGeneration;
    Future<JSONObject> prepared = nextAhead.take(episodeKey(site, video, episode), SystemClock.elapsedRealtime());
    boolean sameLine = site.optString("id").equals(Json.child(play, "site").optString("id"))
        && episode.optString("flag").equals(Json.child(play, "episodeInfo").optString("flag"));
    int quality = sameLine ? play.optInt("quality", 0) : 0;
    boolean wasPlaying = player.getPlayWhenReady();
    player.pause();
    app().io.execute(() -> {
      try {
        JSONObject result = null;
        if (prepared != null) {
          try { result = prepared.get(); }
          catch (ExecutionException | CancellationException ignored) { /* resolve again below */ }
        }
        if (result == null) result = automatic ? app().engine.playback(site, video, episode, quality)
            : app().engine.resolveEpisode(site, video, episode, quality);
        final JSONObject resolved = result;
        runOnUiThread(() -> {
          if (generation != operationGeneration || isFinishing()) return;
          play = resolved;
          resume = position;
          recovery = new PlaybackRecovery();
          title.setText(play.optString("name"));
          subtitle.setText(play.optString("episode"));
          seekingNext = false;
          loadCurrent();
          if (!foreground) resumeWhenForeground = wasPlaying;
          if (!wasPlaying) player.pause();
        });
      } catch (Exception error) {
        runOnUiThread(() -> {
          if (generation != operationGeneration || isFinishing()) return;
          seekingNext = false;
          if (!foreground) { resumeWhenForeground = wasPlaying; return; }
          if (wasPlaying && player != null) player.play();
          if (automatic) {
            failedVideoLines.add(episode.optString("flag"));
            if (!fallbackVideo(position)) showPlaybackError(error, position);
          } else Toast.makeText(this, Json.message(error), Toast.LENGTH_LONG).show();
        });
      }
    });
  }

  private void changeSource() {
    if (!catalogVideo() || seekingNext) return;
    JSONObject wanted = Json.child(play, "video");
    List<JSONObject> sites = VideoSearch.candidates(wanted, Json.child(play, "site").optString("id"));
    if (sites.isEmpty()) {
      Toast.makeText(this, "暂无其他可用片源", Toast.LENGTH_SHORT).show();
      return;
    }
    List<VideoGroups.Source> matches = new ArrayList<>();
    ArrayAdapter<String> labels = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
    VideoSearch search = new VideoSearch(sites);
    if (sourceDialog != null) sourceDialog.dismiss();
    int generation = operationGeneration;
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("正在查找其他片源…")
        .setAdapter(labels, (d, index) -> {
          if (generation == operationGeneration) loadSource(matches.get(index));
        }).setNegativeButton("返回", null).show();
    sourceDialog = dialog;
    dialog.setOnDismissListener(d -> {
      search.cancel();
      if (sourceDialog == dialog) sourceDialog = null;
    });
    search.start(play.optString("name"), (site, videos, done) -> {
      if (generation != operationGeneration) { dialog.dismiss(); return; }
      if (videos != null) for (JSONObject video : videos) {
        if (!VideoMatch.compatible(wanted, video)) continue;
        VideoGroups.Source source = new VideoGroups.Source(site, video);
        matches.add(source);
        labels.add(source.label());
        if (labels.getCount() == 1) {
          dialog.getListView().requestFocus();
          dialog.getListView().setSelection(0);
        }
      }
      if (done) dialog.setTitle(matches.isEmpty() ? "未找到同名片源" : "选择其他片源");
    });
  }

  private void loadSource(VideoGroups.Source source) {
    int generation = operationGeneration;
    Toast.makeText(this, "正在匹配当前集…", Toast.LENGTH_SHORT).show();
    app().io.execute(() -> {
      try {
        JSONObject video = app().engine.detail(source.site, source.video);
        List<JSONObject> episodes = Catalog.episodes(video);
        if (episodes.isEmpty() || !VideoMatch.compatible(source.video, video))
          throw new IOException("此片源未返回匹配的选集");
        runOnUiThread(() -> {
          if (generation != operationGeneration || !foreground || isFinishing() || seekingNext) return;
          JSONObject wanted = Json.child(play, "video");
          if (!VideoMatch.compatible(wanted, video)) {
            Toast.makeText(this, "片源详情与当前影片不符", Toast.LENGTH_SHORT).show();
            return;
          }
          JSONObject current = Json.child(play, "episodeInfo");
          JSONObject match = VideoMatch.find(current, episodes);
          if (match != null && VideoMatch.confirmed(wanted, video)) {
            changeEpisode(source.site, video, match, player.getCurrentPosition(), false);
            return;
          }
          String[] labels = new String[episodes.size()];
          for (int i = 0; i < labels.length; i++) labels[i] = episodes.get(i).optString("flag")
              + " · " + episodes.get(i).optString("name");
          new AlertDialog.Builder(this).setTitle("请确认同一集 · " + current.optString("name"))
              .setItems(labels, (d, i) -> {
                if (generation == operationGeneration)
                  changeEpisode(source.site, video, episodes.get(i), player.getCurrentPosition(), false);
              }).setNegativeButton("取消", null).show();
        });
      } catch (Exception error) {
        runOnUiThread(() -> {
          if (generation == operationGeneration && foreground)
            Toast.makeText(this, Json.message(error), Toast.LENGTH_LONG).show();
        });
      }
    });
  }

  private long seekMillis() {
    return Math.max(5, Math.min(60, app().repository.settings.getInt("player.seekSeconds", 10))) * 1000L;
  }

  private String episodeKey(JSONObject site, JSONObject video, JSONObject episode) {
    return site.optString("id") + "|" + video.optString("vod_id")
        + "|" + episode.optString("id") + "|" + episode.optString("flag") + "|" + play.optInt("quality", 0);
  }
  private void prefetchNext() {
    if (seekingNext || recoveryScheduled || play.optBoolean("live") || play.optBoolean("music")
        || play.optBoolean("complete") || !player.isPlaying()
        || !app().repository.settings.getBoolean("player.prefetchNext", true)) return;
    long duration = player.getDuration(), position = player.getCurrentPosition();
    if (duration <= 0 || position < 5000 || (duration > 600_000 && duration - position > 30_000)) return;
    JSONObject episode = EpisodePlaylist.next(play);
    if (episode == null) return;
    JSONObject site = Json.copy(Json.child(play, "site")), video = Json.copy(Json.child(play, "video"));
    int quality = play.optInt("quality", 0);
    nextAhead.begin(episodeKey(site, video, episode), SystemClock.elapsedRealtime(),
        () -> app().engine.playback(site, video, episode, quality), nextResolver);
  }

  private void restoreTrackChoices() {
    if (player == null) return;
    for (int type : new int[] {C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT}) {
      if (type == C.TRACK_TYPE_AUDIO ? audioChoiceApplied : subtitleChoiceApplied) continue;
      if (type == C.TRACK_TYPE_TEXT && app().repository.settings.getBoolean("player.subtitleOff", false)) {
        subtitleChoiceApplied = true;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
            .setTrackTypeDisabled(type, true).build());
        continue;
      }
      List<TrackChoice> choices = new ArrayList<>();
      List<TrackSelectionOverride> overrides = new ArrayList<>();
      for (Tracks.Group group : player.getCurrentTracks().getGroups()) if (group.getType() == type)
        for (int i = 0; i < group.length; i++) if (group.isTrackSupported(i)) {
          Format format = group.getTrackFormat(i);
          choices.add(new TrackChoice(format.label, format.language));
          overrides.add(new TrackSelectionOverride(group.getMediaTrackGroup(), i));
        }
      String prefix = type == C.TRACK_TYPE_TEXT ? "player.subtitle" : "player.audio";
      int index = new TrackChoice(app().repository.settings.getString(prefix + ".name", ""),
          app().repository.settings.getString(prefix + ".language", "")).find(choices);
      if (index >= 0) {
        if (type == C.TRACK_TYPE_AUDIO) audioChoiceApplied = true; else subtitleChoiceApplied = true;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
            .setTrackTypeDisabled(type, false).setOverrideForType(overrides.get(index)).build());
      }
    }
  }

  private boolean fallbackLive() {
    if (!foreground || !play.optBoolean("live") || released || seekingNext || recoveryScheduled
        || !app().repository.settings.getBoolean("player.liveFallback", true)) return false;
    JSONObject line = LiveChannels.nextLine(play, failedLiveLines);
    if (line == null) return false;
    recoveryScheduled = true;
    final int generation = ++operationGeneration;
    retry = () -> {
      if (released || generation != operationGeneration) return;
      recoveryScheduled = false;
      play = LiveChannels.withLine(play, line); resume = 0;
      Toast.makeText(this, "线路不可用，切换到" + line.optString("episode", "备用线路"), Toast.LENGTH_SHORT).show();
      title.setText(play.optString("name")); subtitle.setText(play.optString("episode"));
      loadCurrent();
    };
    handler.postDelayed(retry, 500);
    return true;
  }

  private void liveMenu() {
    new AlertDialog.Builder(this).setTitle(play.optString("name"))
        .setItems(new String[] {"频道列表", "切换线路"}, (dialog, which) -> {
          List<JSONObject> items = Json.objects(Json.array(play.opt(which == 0 ? "liveChannels" : "liveLines")));
          if (items.isEmpty()) { Toast.makeText(this, "没有其他频道或线路", Toast.LENGTH_SHORT).show(); return; }
          String[] labels = new String[items.size()];
          for (int i = 0; i < labels.length; i++) labels[i] = items.get(i).optString(which == 0 ? "name" : "episode");
          new AlertDialog.Builder(this).setTitle(which == 0 ? "频道" : "线路")
              .setItems(labels, (d, index) -> selectLive(items.get(index), which == 0)).setNegativeButton("返回", null).show();
        }).setNegativeButton("返回", null).show();
  }
  private void selectLive(JSONObject selected, boolean channel) {
    cancelRecovery(); nextAhead.clear(); operationGeneration++; failedLiveLines.clear();
    if (channel) {
      JSONObject target = Json.copy(selected);
      try { target.put("liveChannels", play.opt("liveChannels")); }
      catch (JSONException impossible) { throw new IllegalArgumentException(impossible); }
      List<JSONObject> lines = Json.objects(Json.array(target.opt("liveLines")));
      play = lines.isEmpty() ? target : LiveChannels.withLine(target, lines.get(0));
    } else play = LiveChannels.withLine(play, selected);
    resume = 0; recovery = new PlaybackRecovery();
    title.setText(play.optString("name")); subtitle.setText(play.optString("episode"));
    loadCurrent();
  }
  private boolean switchLiveNeighbor(int direction) {
    List<JSONObject> channels = Json.objects(Json.array(play.opt("liveChannels")));
    if (channels.size() < 2) return false;
    String current = play.optString("liveChannelId", play.optString("id"));
    for (int i = 0; i < channels.size(); i++) if (channels.get(i).optString("id").equals(current)) {
      selectLive(channels.get((i + channels.size() + direction) % channels.size()), true); return true;
    }
    return false;
  }

  private void qualities() {
    List<JSONObject> qualities = Json.objects(Json.array(play.opt("qualities")));
    if (qualities.size() <= 1) {
      Toast.makeText(this, "此线路没有其他清晰度", Toast.LENGTH_SHORT).show();
      return;
    }
    String[] labels = new String[qualities.size()];
    int selected = play.optInt("quality", 0);
    for (int index = 0; index < labels.length; index++) {
      String name = qualities.get(index).optString("name", "清晰度 " + (index + 1));
      labels[index] = (index == selected ? "● " : "") + name;
    }
    new AlertDialog.Builder(this)
        .setTitle("选择清晰度")
        .setItems(labels, (dialog, index) -> chooseQuality(index))
        .setNegativeButton("取消", null)
        .show();
  }

  private void chooseQuality(int quality) {
    if (seekingNext || quality == play.optInt("quality", 0) || player == null) return;
    save();
    cancelRecovery();
    nextAhead.clear();
    seekingNext = true;
    final int generation = ++operationGeneration;
    final long position = player.getCurrentPosition();
    final boolean wasPlaying = player.getPlayWhenReady();
    player.pause();
    JSONObject site = Json.child(play, "site"), video = Json.child(play, "video");
    JSONObject episode = Json.child(play, "episodeInfo");
    app()
        .io
        .execute(
            () -> {
              try {
                JSONObject result = app().engine.playback(site, video, episode, quality);
                runOnUiThread(
                    () -> {
                      if (generation != operationGeneration || isFinishing()) return;
                      play = result;
                      resume = position;
                      recovery = new PlaybackRecovery();
                      loadCurrent();
                      if (!wasPlaying) player.pause();
                      seekingNext = false;
                      Toast.makeText(this, "已切换清晰度", Toast.LENGTH_SHORT).show();
                    });
              } catch (Exception error) {
                android.util.Log.w("Yingxia.Player", "Cannot switch quality", error);
                runOnUiThread(
                    () -> {
                      if (generation != operationGeneration || isFinishing()) return;
                      seekingNext = false;
                      Toast.makeText(this, "清晰度切换失败：" + Json.message(error), Toast.LENGTH_LONG)
                          .show();
                      if (wasPlaying) player.play();
                    });
              }
            });
  }

  private void speed() {
    float[] speeds = {.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f};
    String[] labels = new String[speeds.length];
    for (int i = 0; i < labels.length; i++) labels[i] = speeds[i] + "×";
    new AlertDialog.Builder(this)
        .setTitle("播放速度")
        .setItems(labels, (d, i) -> player.setPlaybackSpeed(speeds[i]))
        .show();
  }

  private void aspect() {
    new AlertDialog.Builder(this)
        .setTitle("画面比例")
        .setItems(
            new String[] {"适应屏幕", "填满屏幕", "拉伸"},
            (d, i) ->
                view.setResizeMode(
                    i == 0
                        ? AspectRatioFrameLayout.RESIZE_MODE_FIT
                        : i == 1
                            ? AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            : AspectRatioFrameLayout.RESIZE_MODE_FILL))
        .show();
  }

  private void tracks() {
    List<String> labels = new ArrayList<>();
    List<Runnable> actions = new ArrayList<>();
    labels.add("关闭字幕");
    actions.add(() -> {
      app().repository.settings.edit().putBoolean("player.subtitleOff", true).apply();
      subtitleChoiceApplied = true;
      player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
          .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
    });
    for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
      int type = group.getType();
      if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) continue;
      for (int i = 0; i < group.length; i++) {
        final int index = i;
        if (!group.isTrackSupported(i)) continue;
        Format f = group.getTrackFormat(i);
        labels.add(
            (type == C.TRACK_TYPE_TEXT ? "字幕 · " : "音轨 · ")
                + (f.label != null ? f.label : f.language != null ? f.language : "" + (i + 1)));
        actions.add(() -> {
          String prefix = type == C.TRACK_TYPE_TEXT ? "player.subtitle" : "player.audio";
          app().repository.settings.edit().putString(prefix + ".name", f.label == null ? "" : f.label)
              .putString(prefix + ".language", f.language == null ? "" : f.language)
              .putBoolean("player.subtitleOff", type == C.TRACK_TYPE_TEXT ? false
                  : app().repository.settings.getBoolean("player.subtitleOff", false)).apply();
          if (type == C.TRACK_TYPE_TEXT) subtitleChoiceApplied = true; else audioChoiceApplied = true;
          player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
              .setTrackTypeDisabled(type, false)
              .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), index)).build());
        });
      }
    }
    new AlertDialog.Builder(this)
        .setTitle("音轨与字幕")
        .setItems(labels.toArray(new String[0]), (d, i) -> actions.get(i).run())
        .show();
  }

  @Override
  public boolean onKeyDown(int code, KeyEvent event) {
    if (code == KeyEvent.KEYCODE_MENU) {
      episodes();
      return true;
    }
    if (play.optBoolean("live") && (code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_CHANNEL_DOWN
        || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || ((code == KeyEvent.KEYCODE_DPAD_UP
        || code == KeyEvent.KEYCODE_DPAD_DOWN) && !view.isControllerFullyVisible()))) {
      switchLiveNeighbor(code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_DPAD_UP
          || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS ? -1 : 1);
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_NEXT) {
      next();
      return true;
    }
    if ((code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
        && !view.isControllerFullyVisible()) {
      if (play.optBoolean("live")) { episodes(); return true; }
      player.seekTo(
          Math.max(
              0,
              player.getCurrentPosition()
                  + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? seekMillis() : -seekMillis())));
      view.showController();
      return true;
    }
    return super.onKeyDown(code, event);
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    if (player != null) state.putLong("position", player.getCurrentPosition());
  }

  @Override
  protected void onStart() {
    super.onStart();
    foreground = true;
    if (player != null && player.getPlayerError() != null && !recoveryScheduled) {
      if (!fallbackLive()) scheduleRecovery(player.getPlayerError(), Math.max(0, player.getCurrentPosition()));
    }
    if (player != null && resumeWhenForeground) player.play();
    if (player != null) {
      handler.removeCallbacks(progress);
      handler.removeCallbacks(sourceSkip);
      handler.postDelayed(progress, 5000);
      handler.postDelayed(sourceSkip, 250);
    }
  }

  @Override
  protected void onStop() {
    foreground = false;
    if (sourceDialog != null) sourceDialog.dismiss();
    super.onStop();
    nextAhead.clear();
    cancelRecovery();
    save();
    handler.removeCallbacks(progress);
    handler.removeCallbacks(sourceSkip);
    if (player != null) {
      resumeWhenForeground = player.getPlayWhenReady();
      player.pause();
    }
  }

  @Override
  protected void onDestroy() {
    nextAhead.clear();
    nextResolver.shutdownNow();
    if (current() == this) active.clear();
    released = true;
    operationGeneration++;
    cancelRecovery();
    handler.removeCallbacksAndMessages(null);
    if (player != null) {
      view.setPlayer(null);
      player.release();
      player = null;
    }
    super.onDestroy();
  }

  @Override
  public void onBackPressed() {
    if (view.isControllerFullyVisible()) {
      view.hideController();
      return;
    }
    super.onBackPressed();
  }
}
