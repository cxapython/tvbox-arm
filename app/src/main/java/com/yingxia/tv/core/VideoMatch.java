package com.yingxia.tv.core;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Strict identities for playback. Fuzzy search ranking must never choose an episode. */
public final class VideoMatch {
  private VideoMatch() {}

  private static final Pattern YEAR = Pattern.compile("(19|20)\\d{2}");
  private static final Pattern LINE_SEASON = Pattern.compile(
      "第([零〇一二两三四五六七八九十百0-9]+)季|(?:^|[^a-z])s(?:eason)?[ ._-]*([0-9]+)(?![0-9])",
      Pattern.CASE_INSENSITIVE);
  private static final Pattern NUMBER = Pattern.compile(
      "(?:s0*(\\d+)e|第0*(\\d+)季第?|ep?|第)?0*(\\d+)(集|话|期)?", Pattern.CASE_INSENSITIVE);

  public static String year(JSONObject video) {
    Matcher match = YEAR.matcher(video.optString("vod_year", video.optString("year")));
    return match.find() ? match.group() : "";
  }

  private static String kind(JSONObject video) {
    String type = video.optString("mediaType", video.optString("type_name"));
    if (type.equals("movie") || type.contains("电影") || type.endsWith("片")) return "movie";
    if (type.equals("tv") || type.equals("television") || type.contains("剧") || type.contains("连续")) return "tv";
    return "";
  }

  private static String title(JSONObject video) {
    return TitleMatch.normalize(Catalog.clean(video.optString("vod_name", video.optString("name"))));
  }

  public static String groupKey(JSONObject video) {
    String title = title(video);
    return title.isEmpty() || "folder".equals(video.optString("vod_tag")) ? ""
        : title + "|" + year(video) + "|" + kind(video);
  }

  public static boolean compatible(JSONObject wanted, JSONObject found) {
    String name = title(wanted);
    return !name.isEmpty() && name.equals(title(found)) && !"folder".equals(found.optString("vod_tag"))
        && (year(wanted).isEmpty() || year(found).isEmpty() || year(wanted).equals(year(found)))
        && (kind(wanted).isEmpty() || kind(found).isEmpty() || kind(wanted).equals(kind(found)));
  }

  public static boolean confirmed(JSONObject wanted, JSONObject found) {
    return compatible(wanted, found) && !year(wanted).isEmpty() && year(wanted).equals(year(found));
  }

  /** Do not turn a range, trailer, date or a different season into the same episode. */
  public static String episodeKey(JSONObject episode) {
    if (episode.has("seasonEpisode")) return episode.optString("seasonEpisode");
    String name = episode.optString("name").trim().toLowerCase(Locale.ROOT).replace(" ", "");
    Matcher match = NUMBER.matcher(name);
    String season = null;
    if (match.matches()) {
      season = match.group(1) == null ? match.group(2) : match.group(1);
      name = ("期".equals(match.group(4)) ? "p" : "e") + match.group(3);
    }
    if (season == null) {
      Matcher line = LINE_SEASON.matcher(episode.optString("flag"));
      if (line.find()) {
        String value = line.group(1) == null ? line.group(2) : line.group(1);
        season = String.valueOf(Catalog.chineseNumber(value));
      }
    }
    return season == null || name.isEmpty() ? name : "s" + season + name;
  }

  public static String markKey(JSONObject episode) {
    return episode.optString("flag") + "\u001f" + episodeKey(episode);
  }

  public static Map<String, List<JSONObject>> lines(List<JSONObject> episodes) {
    Map<String, List<JSONObject>> lines = new LinkedHashMap<>();
    for (JSONObject e : episodes)
      lines.computeIfAbsent(e.optString("flag"), k -> new ArrayList<>()).add(e);
    return lines;
  }

  /** Return a unique match within one line. Never fall back to list index. */
  public static JSONObject onLine(JSONObject current, List<JSONObject> line) {
    String key = episodeKey(current);
    if (key.isEmpty()) return null;
    JSONObject match = null;
    for (JSONObject e : line) {
      if (!key.equals(episodeKey(e))) continue;
      if (match != null) return null;
      match = e;
    }
    return match;
  }

  public static JSONObject find(JSONObject current, List<JSONObject> episodes) {
    Map<String, List<JSONObject>> lines = lines(episodes);
    List<JSONObject> original = lines.get(current.optString("flag"));
    if (original != null) {
      JSONObject exact = onLine(current, original);
      if (exact != null) return exact;
    }
    for (List<JSONObject> line : lines.values()) {
      JSONObject match = onLine(current, line);
      if (match != null) return match;
    }
    return null;
  }

  public static JSONObject alternate(JSONObject current, List<JSONObject> episodes, Set<String> failed) {
    Map<String, List<JSONObject>> lines = lines(episodes);
    String flag = current.optString("flag");
    List<JSONObject> original = lines.get(flag);
    if (original == null || onLine(current, original) == null) return null;
    for (Map.Entry<String, List<JSONObject>> line : lines.entrySet()) {
      if (flag.equals(line.getKey()) || failed.contains(line.getKey())) continue;
      JSONObject match = onLine(current, line.getValue());
      if (match == null && original.size() == 1 && line.getValue().size() == 1
          && filmLabel(current) && filmLabel(line.getValue().get(0))) match = line.getValue().get(0);
      if (match != null && !current.optString("url").equals(match.optString("url"))) return match;
    }
    return null;
  }

  public static boolean sameEpisode(JSONObject current, JSONObject target, List<JSONObject> episodes) {
    if (current.optString("id").equals(target.optString("id"))) return true;
    if (current.optString("flag").equals(target.optString("flag"))) return false;
    Map<String, List<JSONObject>> lines = lines(episodes);
    List<JSONObject> from = lines.get(current.optString("flag"));
    List<JSONObject> to = lines.get(target.optString("flag"));
    if (from == null || to == null || onLine(current, from) == null) return false;
    JSONObject match = onLine(current, to);
    return (match != null && match.optString("id").equals(target.optString("id")))
        || (from.size() == 1 && to.size() == 1 && filmLabel(current) && filmLabel(target));
  }

  private static boolean filmLabel(JSONObject e) {
    return episodeKey(e).matches("正片|播放|高清|蓝光|hd|bd|1080p|720p|4k");
  }
}
