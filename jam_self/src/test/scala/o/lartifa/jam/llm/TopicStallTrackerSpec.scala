package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Runtime, Task, Unsafe, ZIO}

import java.util.concurrent.atomic.AtomicReference

class TopicStallTrackerSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "TopicStallTracker" should "downshift after advice is rejected and recover once bot steps back" in {
    val t = new TopicStallTracker(nowMs = () => 1_000L)
    t.noteHuman("g1", "这电脑好卡")
    t.noteBotReply("g1", "你可以先清一下垃圾文件")
    t.shouldDownshift("g1") shouldBe false

    t.noteHuman("g1", "不用了")
    t.shouldDownshift("g1") shouldBe true
    t.replyHardHint("g1") should include("禁止再提任何方案")
    t.judgeHint("g1") should include("优先不回")

    // Bot 顺台阶给了不含建议的情绪回复后，应解除降档恢复正常
    t.noteBotReply("g1", "行吧那先歇会儿，卡死人确实烦")
    t.shouldDownshift("g1") shouldBe false
  }

  it should "downshift after two advice rounds without progress and not misfire on casual words" in {
    val t = new TopicStallTracker(nowMs = () => 1_000L)
    t.noteHuman("g_casual", "今天去吃火锅")
    t.noteBotReply("g_casual", "哈哈然后你点了毛肚吗，应该很好吃")
    t.noteHuman("g_casual", "对呀特别香")
    t.noteBotReply("g_casual", "可以可以，然后记得多喝水")
    t.shouldDownshift("g_casual") shouldBe false

    t.noteHuman("g_adv", "电脑老蓝屏")
    t.noteBotReply("g_adv", "你可以先排查下内存条")
    t.noteBotReply("g_adv", "建议重装一下显卡驱动试试")
    t.shouldDownshift("g_adv") shouldBe true
  }

  it should "reset when topic shifts or stays idle too long" in {
    var now = 1_000L
    val t = new TopicStallTracker(nowMs = () => now, idleClearMs = 100L)
    t.noteBotReply("g2", "你可以先备份一下")
    t.noteBotReply("g2", "建议再重启一次")
    t.shouldDownshift("g2") shouldBe true

    t.noteHuman("g2", "不说这个了，今天吃啥")
    t.shouldDownshift("g2") shouldBe false

    t.noteBotReply("g2", "你可以先备份一下")
    t.noteBotReply("g2", "建议再重启一次")
    t.shouldDownshift("g2") shouldBe true
    now = 1_000L + 200L
    t.noteHuman("g2", "你好呀")
    t.shouldDownshift("g2") shouldBe false
  }

  "ChatFallbackService.loadPersonaFacts" should "inline short persona facts without embedding and fall back to vector with recent context when long" in {
    val baseCfg = LLMChatConfig.fromRoot(com.typesafe.config.ConfigFactory.empty(), jamConfigPath = "")
    val embeddedInput = new AtomicReference[String]("")
    val stubEmbedder = new OpenAiEmbeddingClient(() => baseCfg) {
      override def embed(text: String): Task[Array[Float]] = {
        embeddedInput.set(text)
        ZIO.fail(new RuntimeException("stub-stop-after-capture"))
      }
    }
    val service = new ChatFallbackService(embedder = stubEmbedder)

    val shortCfg = baseCfg.copy(
      personaFactsText = "# 注释\n【小节】\n喜欢吃甜食\n怕黑",
      personaFactsInlineMaxChars = 1200,
      embeddingModel = "text-embedding-3-small",
    )
    val inlined = run(service.loadPersonaFacts("你喜欢吃什么", shortCfg, recentPlain = Seq("前一句")))
    inlined shouldBe "- 喜欢吃甜食\n- 怕黑"
    embeddedInput.get() shouldBe ""

    val longCfg = shortCfg.copy(
      personaFactsText = "很长很长的设定正文" * 20,
      personaFactsInlineMaxChars = 20,
      personaFactsTopK = 2,
    )
    val recalled = run(
      service.loadPersonaFacts(
        "那你怕黑吗",
        longCfg,
        recentPlain = Seq("第一句无关", "第二句历史", "第三句历史"),
      ),
    )
    recalled shouldBe ""
    embeddedInput.get() shouldBe "第二句历史\n第三句历史\n那你怕黑吗"
  }
}
