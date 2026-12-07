package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyBubblesSpec extends AnyFlatSpec with Matchers {

  "ReplyBubbles.stripThinking" should "drop think tags and reasoning lines" in {
    ReplyBubbles.stripThinking("<think>先推一遍</think>你好呀") shouldBe "你好呀"
    ReplyBubbles.stripThinking("思考：别说出来\n其实还好") shouldBe "其实还好"
    ReplyBubbles.stripThinking("<think>未闭合") shouldBe ""
  }

  "ReplyBubbles.splitSentences" should "cut on Chinese ends and keep decimals" in {
    ReplyBubbles.splitSentences("你好。世界！") shouldBe List("你好。", "世界！")
    ReplyBubbles.splitSentences("价格是3.14元左右") shouldBe List("价格是3.14元左右")
    ReplyBubbles.splitSentences("没有标点一整段") shouldBe List("没有标点一整段")
  }

  "ReplyBubbles.pack" should "group 2 to 3 short sentences and isolate long ones" in {
    ReplyBubbles.pack(List("短一。", "短二。")) shouldBe List("短一。短二。")
    ReplyBubbles.pack(List("短一。", "短二。", "短三。")) shouldBe List("短一。短二。短三。")
    ReplyBubbles.pack(List("一。", "二。", "三。", "四。")) shouldBe List("一。二。三。", "四。")
    val long = ("长" * (ReplyBubbles.LongSentenceChars + 1)) + "。"
    ReplyBubbles.pack(List(long, "短一。", "短二。")) shouldBe List(long, "短一。短二。")
  }

  "ReplyBubbles.bubbles" should "strip then pack without truncating total chars" in {
    ReplyBubbles.bubbles("<think>x</think>你好。世界！下一段。第四句。") shouldBe List("你好。世界！下一段。", "第四句。")
    val longBody = (1 to 10).map(i => s"第${i}句内容稍微长一点点好方便凑字数。").mkString
    val out = ReplyBubbles.bubbles(longBody)
    out.mkString shouldBe longBody
  }

  "ReplyBubbles.clipAtSentence" should "prefer sentence or clause boundary when exceeding maxChars" in {
    ReplyBubbles.clipAtSentence("第一句已经说完。第二句很长很长要被截掉很多内容", 15) shouldBe "第一句已经说完。"
    ReplyBubbles.clipAtSentence("这是一段很长没有句号的话，但是中间有一个逗号用来断开看看效果", 20) shouldBe "这是一段很长没有句号的话"
    ReplyBubbles.clipAtSentence("短回复", 80) shouldBe "短回复"
  }

  "ReplyBubbles.splitInTwo" should "split normal sentences into two messages while protecting quotes and parens" in {
    ReplyBubbles.splitInTwo("今天天气不错！不过我还是想睡觉。") shouldBe List("今天天气不错！", "不过我还是想睡觉。")
    ReplyBubbles.splitInTwo("哈哈，这也太离谱了吧") shouldBe List("哈哈", "这也太离谱了吧")
    ReplyBubbles.splitInTwo("他说“别急，慢慢来”，我就真等了") shouldBe List("他说“别急，慢慢来”", "我就真等了")
    ReplyBubbles.splitInTwo("（小声说，别告诉别人）我其实偷偷买了，等下分你") shouldBe List("（小声说，别告诉别人）我其实偷偷买了", "等下分你")
    ReplyBubbles.splitInTwo("看这句「算了！不去了」就好") shouldBe List("看这句「算了！不去了」就好")
    ReplyBubbles.splitInTwo("价格是3.14元，不算贵") shouldBe List("价格是3.14元", "不算贵")
    ReplyBubbles.splitInTwo("差不多1,000块吧，反正不便宜") shouldBe List("差不多1,000块吧", "反正不便宜")
    ReplyBubbles.splitInTwo("等下啊……我想想先") shouldBe List("等下啊……", "我想想先")
    ReplyBubbles.splitInTwo("好吧～那你早点睡") shouldBe List("好吧～", "那你早点睡")
    ReplyBubbles.splitInTwo("其实吧——也不是不行") shouldBe List("其实吧——", "也不是不行")
    ReplyBubbles.splitInTwo("[CQ:at,qq=123] 你来了啊，我还以为你不回呢") shouldBe List("[CQ:at,qq=123] 你来了啊", "我还以为你不回呢")
    ReplyBubbles.splitInTwo("就这一句没法切") shouldBe List("就这一句没法切")
    ReplyBubbles.splitInTwo("it's fine，真的没事") shouldBe List("it's fine", "真的没事")
  }

  "ReplyBubbles.splitWithBreathing" should "split by all outer separators and probabilistically merge adjacent pairs" in {
    val sample = "香菜啊，还行，不讨厌也不至于专门去夹"
    // 全切分
    ReplyBubbles.splitWithBreathing(sample, mergeProb = 0.0) shouldBe List(
      "香菜啊",
      "还行",
      "不讨厌也不至于专门去夹",
    )
    // 前两段合并
    ReplyBubbles.splitWithBreathing(sample, mergeProb = 0.35, nextDouble = () => 0.1) shouldBe List(
      "香菜啊，还行",
      "不讨厌也不至于专门去夹",
    )
    // 第一段独立、后两段合并
    val seq = Iterator(0.8, 0.1)
    ReplyBubbles.splitWithBreathing(sample, mergeProb = 0.35, nextDouble = () => seq.next()) shouldBe List(
      "香菜啊",
      "还行，不讨厌也不至于专门去夹",
    )
    // 成对括号/引号/CQ 码/千分位/小数点保护，且跨换行不合并
    ReplyBubbles.splitWithBreathing(
      "今天下雨。他说“别急，慢慢来”，我点点头！",
      mergeProb = 0.0,
    ) shouldBe List("今天下雨。", "他说“别急，慢慢来”", "我点点头！")
    ReplyBubbles.splitWithBreathing(
      "[CQ:at,qq=123] 价格是3.14元，差不多1,000块吧，反正不便宜",
      mergeProb = 0.0,
    ) shouldBe List("[CQ:at,qq=123] 价格是3.14元", "差不多1,000块吧", "反正不便宜")
    ReplyBubbles.splitWithBreathing("第一行\n第二行", mergeProb = 1.0) shouldBe List("第一行", "第二行")
    ReplyBubbles.splitWithBreathing("A，，B", mergeProb = 0.0) shouldBe List("A", "B")
  }

  "ReplyBubbles.guardTinyJunkParts" should "replace multi tiny junk bubbles with soft fallback" in {
    ReplyBubbles.guardTinyJunkParts(List("毛", "毛", "毛肚")) shouldBe List(ReplyBubbles.SoftJunkFallback)
    ReplyBubbles.needsSoftJunkFallback(List("毛", "毛", "毛肚")) shouldBe true
  }

  it should "keep single short replies and normal multi-bubble chat" in {
    ReplyBubbles.guardTinyJunkParts(List("？")) shouldBe List("？")
    ReplyBubbles.guardTinyJunkParts(List("草")) shouldBe List("草")
    ReplyBubbles.guardTinyJunkParts(List("香菜啊", "还行")) shouldBe List("香菜啊", "还行")
    ReplyBubbles.guardTinyJunkParts(List("毛", "其实葱和习本来就不能同框")) shouldBe
      List("毛", "其实葱和习本来就不能同框")
  }

  it should "not replace intentional emotion stacks split into bubbles" in {
    ReplyBubbles.guardTinyJunkParts(List("啊", "啊", "啊")) shouldBe List("啊", "啊", "啊")
    ReplyBubbles.needsSoftJunkFallback(List("啊啊啊", "啊啊")) shouldBe false
  }

  "ReplyBubbles.stripTrailingPunctuation" should "strip ending punctuation while preserving closing parens/quotes" in {
    ReplyBubbles.stripTrailingPunctuation("今天天气不错！") shouldBe "今天天气不错"
    ReplyBubbles.stripTrailingPunctuation("哈哈。") shouldBe "哈哈"
    ReplyBubbles.stripTrailingPunctuation("真的吗？？") shouldBe "真的吗"
    ReplyBubbles.stripTrailingPunctuation("好吧……") shouldBe "好吧"
    ReplyBubbles.stripTrailingPunctuation("他说“别急”。") shouldBe "他说“别急”"
    ReplyBubbles.stripTrailingPunctuation("他说“别急。”") shouldBe "他说“别急。”"
    ReplyBubbles.stripTrailingPunctuation("（小声）") shouldBe "（小声）"
    ReplyBubbles.stripTrailingPunctuation("100%") shouldBe "100%"
    ReplyBubbles.stripTrailingPunctuation("……") shouldBe "……"
    ReplyBubbles.stripTrailingPunctuation("   ") shouldBe ""
  }

  "ReplyBubbles.parseMultiLineOutput" should "split by line tags and ignore unapproved ids" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
    val l1 = TopicLineGrouper.CandidateLine("L1", 10L, 1L, List("甲"), List("甲：早"), false, false, false, 1, 1L)
    val l2 = TopicLineGrouper.CandidateLine("L2", 20L, 2L, List("乙"), List("乙：中午吃啥"), true, false, true, 1, 2L)
    val approved = List(ApprovedLine(l1, LineAction.Light), ApprovedLine(l2, LineAction.Deep(false)))

    val parsed = ReplyBubbles.parseMultiLineOutput(
      """[L1] 早呀
        |[L3] 不在获批清单里
        |[L2] 吃炒河粉吧
        |加个蛋更好""".stripMargin,
      approved,
    )
    parsed shouldBe List(
      approved(0) -> "早呀",
      approved(1) -> "吃炒河粉吧\n加个蛋更好",
    )

    // 未按标签输出时仅归属给优先级最高的 1 条线
    val fallback = ReplyBubbles.parseMultiLineOutput("直接只说了一段", approved)
    fallback shouldBe List(approved(1) -> "直接只说了一段")
  }
}
