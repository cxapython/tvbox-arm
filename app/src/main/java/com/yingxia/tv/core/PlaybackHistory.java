package com.yingxia.tv.core;

import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Catalog-only playback history entries; signed stream addresses never enter persistent storage. */
public final class PlaybackHistory {
  public static final int LIMIT = 200;
  private static final String[] TRANSIENT = {
      "url", "header", "headers", "subtitles", "subs", "subt", "skips", "danmaku",
      "decryptKey", "qualities", "episodes"
  };

  private PlaybackHistory() {}

  /** Builds a complete entry before Repository persists it, so a JSON failure cannot write a partial one. */
  public static JSONObject entry(JSONObject play, long position, long duration, long now) {
    // Filter before copying: the complete playlist can contain thousands of URLs.
    JSONObject item = without(play, TRANSIENT);
    try {
      if (play.has("episodeInfo")) item.put("episodeInfo", without(Json.child(play, "episodeInfo"), "url", "header"));
      if (play.has("video")) item.put("video", without(Json.child(play, "video"), "vod_play_url", "header"));
    } catch (JSONException error) {
      throw new IllegalStateException("无法记录剧集", error);
    }
    item = Json.copy(item);
    long savedPosition = duration > 0 ? Math.min(position, duration) : position;
    try {
      item.put("id", play.optString("historyId", play.optString("id")))
          .put("position", savedPosition)
          .put("duration", duration)
          .put("updated", now)
          .put("completed", duration > 0 && savedPosition >= Math.max(0, duration - 1000));
      return item;
    } catch (JSONException error) {
      throw new IllegalStateException("无法更新播放进度", error);
    }
  }

  private static JSONObject without(JSONObject value, String... omitted) {
    List<String> keys = Json.keys(value);
    keys.removeAll(Arrays.asList(omitted));
    try {
      return new JSONObject(value, keys.toArray(new String[0]));
    } catch (JSONException error) {
      throw new IllegalStateException(error);
    }
  }

  // Each mark is [position, duration, completed]. Old single-entry backups remain readable.
  public static JSONArray mark(JSONObject entry, JSONObject episode) {
    String key = VideoMatch.markKey(episode);
    JSONArray saved = Json.child(entry, "episodeMarks").optJSONArray(key);
    if (saved != null) return saved;
    if (entry.has("episodeInfo") && VideoMatch.episodeKey(episode).equals(
        VideoMatch.episodeKey(Json.child(entry, "episodeInfo"))))
      return values(entry);
    return new JSONArray();
  }

  private static JSONArray values(JSONObject entry) {
    return new JSONArray().put(entry.optLong("position")).put(entry.optLong("duration"))
        .put(entry.optBoolean("completed"));
  }

  public static long position(JSONObject entry, JSONObject episode) {
    JSONArray mark = mark(entry, episode);
    return mark.optBoolean(2) ? 0 : mark.optLong(0);
  }

  public static String label(JSONObject entry, JSONObject episode) {
    String name = episode.optString("name");
    JSONArray mark = mark(entry, episode);
    if (mark.optBoolean(2)) return name + " ✓";
    if (mark.optLong(1) <= 0 || mark.optLong(0) <= 0) return name;
    return name + " · " + Math.min(99, 100 * mark.optLong(0) / mark.optLong(1)) + "%";
  }

  private static void mergeMarks(JSONObject item, JSONObject old) {
    if (!item.has("episodeInfo") || item.optBoolean("music")) return;
    try {
      JSONObject marks = Json.copy(Json.child(old, "episodeMarks"));
      if (old.has("episodeInfo")) marks.put(VideoMatch.markKey(Json.child(old, "episodeInfo")), values(old));
      marks.put(VideoMatch.markKey(Json.child(item, "episodeInfo")), values(item));
      item.put("episodeMarks", marks);
    } catch (JSONException error) {
      throw new IllegalStateException("无法保存分集进度", error);
    }
  }

  /** Only a playable catalog identity resumes directly; ordinary favorites still open their details page. */
  public static boolean resumable(JSONObject item) {
    return item.optBoolean("music")
        || Json.child(item, "site").length() > 0
            && !Json.child(item, "video").optString("vod_id").isEmpty()
            && Json.child(item, "episodeInfo").length() > 0;
  }

  /** Most recent first, one row per catalog identity, bounded exactly like the original history. */
  public static JSONArray upsert(JSONArray current, JSONObject item) {
    JSONArray out = new JSONArray();
    out.put(item);
    String id = item.optString("id");
    for (JSONObject old : Json.objects(Json.array(current))) {
      if (old.optString("id").equals(id)) mergeMarks(item, old);
      else if (out.length() < LIMIT) out.put(old);
    }
    return out;
  }
}
