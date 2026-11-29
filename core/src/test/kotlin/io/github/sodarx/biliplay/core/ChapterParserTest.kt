package io.github.sodarx.biliplay.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChapterParserTest {
    @Test
    fun descriptionTimestampsBecomeChapters() {
        val desc = "歌单：\n00:00 晴天\n04:29 - 稻香\n[1:02:03] 七里香\n感谢观看 01:02"
        val list = ChapterParser.fromDescription(desc, 4000)
        assertEquals(listOf("晴天", "稻香", "七里香"), list.map { it.title })
        assertEquals(3723.0, list[2].start, 0.0)
        assertEquals(1, ChapterParser.indexAt(list, 300.0))
    }

    @Test
    fun aFewStrayTimesAreNotATrackList() {
        assertTrue(ChapterParser.fromDescription("02:00 高潮\n03:00 结尾", 300).isEmpty())
    }

    @Test
    fun viewPointsAreParsed() {
        val d =
            JSONObject()
                .put(
                    "view_points",
                    JSONArray()
                        .put(JSONObject().put("from", 0).put("content", "A"))
                        .put(JSONObject().put("from", 200).put("content", "B")),
                )
        assertEquals(listOf(0.0, 200.0), ChapterParser.fromViewPoints(d).map { it.start })
    }
}
