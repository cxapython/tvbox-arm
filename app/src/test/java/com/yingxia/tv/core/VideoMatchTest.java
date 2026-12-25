package com.yingxia.tv.core;

import static org.junit.Assert.*;

import java.util.*;
import org.json.*;
import org.junit.Test;

public class VideoMatchTest {
  private static JSONObject episode(String flag, String name) {
    return Json.obj("flag", flag, "name", name, "url", "https://example.test/" + flag + "/" + name);
  }

  @Test public void fallbackNeverUsesAnotherSeasonAnotherEpisodeOrAnAlreadyFailedLine() {
    JSONObject current = episode("A", "S02E03");
    JSONObject other = episode("B", "S01E03");
    JSONObject match = episode("C", "第2季第3集");
    List<JSONObject> all = List.of(current, other, episode("B", "03"), episode("D", "S02E04"), match);
    assertSame(match, VideoMatch.alternate(current, all, Set.of()));
    assertNull(VideoMatch.alternate(current, all, Set.of("C")));
    assertSame(match, VideoMatch.find(episode("已改名", "S2E3"), List.of(other, match)));
    assertNull(VideoMatch.find(episode("A", "S03E03"), all));
  }

  @Test public void aSeasonOnTheLineIsAlsoPartOfTheIdentity() {
    JSONObject current = episode("第一季", "第03集");
    JSONObject second = episode("第二季", "第03集");
    assertNull(VideoMatch.alternate(current, List.of(current, second), Set.of()));
    assertEquals(VideoMatch.episodeKey(second), VideoMatch.episodeKey(episode("HD", "S02E03")));
  }

  @Test public void shortenedFileNamesKeepSeasonIdentity() {
    List<JSONObject> episodes = Catalog.episodes(Json.obj("vod_play_from", "A$$B", "vod_play_url",
        "show.S02E03.mkv$a$$show.S01E03.mkv$b"));
    assertEquals(2, episodes.size());
    assertNotEquals(VideoMatch.episodeKey(episodes.get(0)), VideoMatch.episodeKey(episodes.get(1)));
    assertNull(VideoMatch.alternate(episodes.get(0), episodes, Set.of()));
  }

  @Test public void uniqueNumberOnlyAndNeverATrailer() {
    JSONObject current = episode("A", "第18集");
    JSONObject match = episode("B", "EP018");
    assertSame(match, VideoMatch.onLine(current, List.of(match, episode("B", "第18集预告"))));
    assertNull(VideoMatch.onLine(current, List.of(match, episode("B", "18"))));
    assertNull(VideoMatch.onLine(current, List.of(episode("B", "第18期"))));
    assertNull(VideoMatch.alternate(current, List.of(current, episode("B", "预告")), Set.of()));
    JSONObject film = episode("a", "正片");
    JSONObject hd = episode("b", "HD");
    assertSame(hd, VideoMatch.alternate(film, List.of(film, hd), Set.of()));
  }

  @Test public void groupingIsStableAndDistinctByYearTypeSeasonAndSource() {
    JSONObject first = Json.obj("vod_id", "1", "vod_name", "庆余年", "vod_year", "2019", "type_name", "国产剧");
    JSONObject second = Json.obj("vod_id", "a", "vod_name", "慶餘年", "vod_year", "2019", "type_name", "电视剧");
    JSONObject wanted = Json.obj("name", "庆余年", "year", 2019, "mediaType", "tv");
    VideoGroups groups = new VideoGroups();
    JSONObject site = Json.obj("id", "a");
    groups.add(site, List.of(first, first));
    List<VideoGroups.Source> card = groups.entries().get(0);
    groups.add(Json.obj("id", "b"), List.of(second));
    assertSame(card, groups.entries().get(0));
    assertEquals(2, card.size());
    assertTrue(VideoMatch.confirmed(wanted, second));
    for (JSONObject wrong : List.of(
        Json.obj("vod_id", "2", "vod_name", "庆余年第二季", "vod_year", "2019"),
        Json.obj("vod_id", "3", "vod_name", "庆余年", "vod_year", "2019", "type_name", "电影"),
        Json.obj("vod_id", "4", "vod_name", "庆余年", "vod_year", "2024"))) {
      groups.add(site, List.of(wrong));
      assertFalse(VideoMatch.compatible(wanted, wrong));
    }
    assertFalse(VideoMatch.confirmed(wanted, Json.obj("vod_name", "庆余年")));
    assertEquals(4, groups.entries().size());
  }

  @Test public void progressSurvivesOtherEpisodesAndDoesNotMarkSkippedOnes() {
    JSONObject first = episode("a", "第1集"), third = episode("a", "第3集");
    JSONArray list = new JSONArray();
    for (JSONObject e : List.of(first, third, episode("a", "第4集"))) {
      JSONObject play = Json.obj("historyId", "site@1", "episodeInfo", e);
      list = PlaybackHistory.upsert(list, PlaybackHistory.entry(play, e == first ? 10000 : 4000, 10000, 1));
    }
    assertEquals(1, list.length());
    JSONObject entry = list.optJSONObject(0);
    assertEquals("第1集 ✓", PlaybackHistory.label(entry, first));
    assertEquals("第3集 · 40%", PlaybackHistory.label(entry, third));
    assertEquals(4000, PlaybackHistory.position(entry, episode("a", "03")));
    assertEquals(0, PlaybackHistory.position(entry, first));
    assertEquals("02", PlaybackHistory.label(entry, episode("a", "02")));
    assertFalse(entry.toString().contains("https://"));
  }
}
