package com.yingxia.tv.core;

import java.util.*;
import org.json.JSONObject;

/** Stable insertion order: a late answer updates the existing card, never moves focus. */
public final class VideoGroups {
  public static final class Source {
    public final JSONObject site, video;
    public Source(JSONObject site, JSONObject video) { this.site = site; this.video = video; }
    public String label() {
      return site.optString("name") + " · " + video.optString("vod_name") + " "
          + VideoMatch.year(video) + " " + video.optString("vod_remarks");
    }
  }

  private final Map<String, List<Source>> groups = new LinkedHashMap<>();
  private final Set<String> seen = new HashSet<>();

  public void add(JSONObject site, List<JSONObject> videos) {
    for (JSONObject video : videos) {
      String id = site.optString("id") + "\u001f" + video.optString("vod_id");
      if (!video.optString("vod_id").isEmpty() && !seen.add(id)) continue;
      String key = VideoMatch.groupKey(video);
      if (key.isEmpty()) key = "#" + groups.size();
      groups.computeIfAbsent(key, k -> new ArrayList<>()).add(new Source(site, video));
    }
  }

  public List<List<Source>> entries() { return new ArrayList<>(groups.values()); }
}
