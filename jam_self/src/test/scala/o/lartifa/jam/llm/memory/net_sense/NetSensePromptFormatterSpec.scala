package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.NetSenseTermRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class NetSensePromptFormatterSpec extends AnyFlatSpec with Matchers {

  private val t0 = LocalDateTime.of(2026, 12, 4, 21, 0)

  "NetSensePromptFormatter" should "format prompt with usage hint and separate master list fields" in {
    val rows = List(
      NetSenseTermRecord(
        id = 1L,
        term = "极速暗器",
        aliases = "急诉暗器",
        meaning = "打计算器 jisuanqi 拆字打出的错字梗",
        usageHint = "笔误时自嘲：在内部火影通道使用极速暗器",
        relatedTerms = "内部火影通道\njisuanqi",
        source = NetSenseSources.TaughtByUser,
        confidence = 3,
        createdAt = t0,
        updatedAt = t0,
      ),
    )
    val prompt = NetSensePromptFormatter.formatForPrompt(rows, maxChars = 200)
    prompt should include("极速暗器：打计算器 jisuanqi 拆字打出的错字梗")
    prompt should include("用法：笔误时自嘲：在内部火影通道使用极速暗器")

    val list = NetSensePromptFormatter.formatList(rows)
    list should include("群友教的")
    list should include("可信度中")
    list should include("别名 急诉暗器")
    list should include("关联 内部火影通道、jisuanqi")
    list should include("用法：笔误时自嘲：在内部火影通道使用极速暗器")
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
