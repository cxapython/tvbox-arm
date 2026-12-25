package com.yingxia.tv.data;

import android.os.Handler;
import android.os.Looper;
import com.yingxia.tv.YingxiaApp;
import com.yingxia.tv.core.*;
import java.util.*;
import java.util.concurrent.Future;
import org.json.JSONObject;

/** A page owns its search. Keep two of the four app workers available for playback and input. */
public final class VideoSearch {
  public interface Listener {
    void answer(JSONObject site, List<JSONObject> videos, boolean done);
  }

  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<Future<?>> tasks = new ArrayList<>();
  private final Queue<JSONObject> pending;
  private volatile boolean cancelled;
  private int running;

  public VideoSearch(List<JSONObject> sites) { pending = new ArrayDeque<>(sites); }

  public void cancel() {
    cancelled = true;
    pending.clear();
    for (Future<?> task : tasks) task.cancel(true);
    tasks.clear();
  }

  public void start(String query, Listener listener) {
    while (!cancelled && running < 2 && !pending.isEmpty()) {
      JSONObject site = pending.remove();
      running++;
      tasks.add(YingxiaApp.get().io.submit(() -> {
        if (cancelled) return;
        List<JSONObject> result;
        try {
          List<JSONObject> videos = Catalog.videos(YingxiaApp.get().engine.call(site,
              Json.obj("wd", query, "pg", "1")));
          result = TitleMatch.ordered(videos, query, v -> v.optString("vod_name"));
        } catch (Exception failure) {
          if (cancelled || Thread.currentThread().isInterrupted()) return;
          if (!JarCallGuard.isBusy(failure)) SourceHealth.shared().recordFailure(SourceHealth.key(site));
          result = null;
        }
        List<JSONObject> answer = result;
        main.post(() -> {
          if (cancelled) return;
          running--;
          if (answer != null) SourceHealth.shared().recordSuccess(SourceHealth.key(site));
          listener.answer(site, answer, running == 0 && pending.isEmpty());
          start(query, listener);
        });
      }));
    }
  }

  /** Prefer a previous successful source, then pinned/visible sources in repository order. */
  public static List<JSONObject> candidates(JSONObject wanted, String exclude) {
    Repository repo = YingxiaApp.get().repository;
    List<JSONObject> sites = repo.sites();
    sites.removeIf(site -> site.optString("id").equals(exclude) || Catalog.isIndex(site)
        || SourceHealth.shared().shouldSkip(SourceHealth.key(site)));
    for (JSONObject entry : repo.visibleLibrary("history")) {
      if (!VideoMatch.compatible(wanted, Json.child(entry, "video"))) continue;
      String previous = Json.child(entry, "site").optString("id");
      sites.sort(Comparator.comparing(site -> !site.optString("id").equals(previous)));
      break;
    }
    return sites;
  }
}
