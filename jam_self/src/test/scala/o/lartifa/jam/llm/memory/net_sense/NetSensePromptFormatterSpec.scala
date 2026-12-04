package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.NetSenseTermRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class NetSensePromptFormatterSpec extends AnyFlatSpec with Matchers {

  private val t0 = LocalDateTime.of(2026, 12, 4, 21, 0)

  "NetSensePromptFormatter" should "format prompt and master list" in {
    val rows = List(
      NetSenseTermRecord(
        id = 1L,
        term = "绝绝子",
        aliases = "绝了",
        meaning = "特别好",
        source = NetSenseSources.TaughtByUser,
        confidence = 3,
        createdAt = t0,
        updatedAt = t0,
      ),
    )
    val prompt = NetSensePromptFormatter.formatForPrompt(rows, maxChars = 80)
    prompt should include("绝绝子：特别好")

    val list = NetSensePromptFormatter.formatList(rows)
    list should include("群友教的")
    list should include("可信度中")
    list should include("别名 绝了")
  }

  it should "omit placeholder meanings from prompt body" in {
    val rows = List(
      NetSenseTermRecord(
        id = 2L,
        term = "yyds",
        meaning = NetSenseMeaning.PendingPlaceholder,
        source = NetSenseSources.NightlyExtract,
        confidence = 2,
        createdAt = t0,
        updatedAt = t0,
      ),
    )
    NetSensePromptFormatter.formatForPrompt(rows) shouldBe ""
  }
}
