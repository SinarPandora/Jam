package o.lartifa.jam.llm

import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.cool.qq.listener.SleepingStateListener
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.*
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.ZIO

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*

class CatchUpUnreadSpec extends AnyFlatSpec with Matchers with CatchUpUnreadSpecSupport {

  "CatchUpUnreadLogic" should "require 15 minutes, cap candidates at 4, and keep daily context 60 only for catch-up" in {
    CatchUpUnreadLogic.longEnough(CatchUpUnreadLogic.AwayMinMs - 1) shouldBe false
    CatchUpUnreadLogic.longEnough(CatchUpUnreadLogic.AwayMinMs) shouldBe true
    CatchUpUnreadLogic.ContextSize shouldBe 60
    CatchUpUnreadLogic.FetchLimit shouldBe math.min(200, 60 * 3 + 8)
    CatchUpUnreadLogic.MaxCandidateLines shouldBe 4
    CatchUpUnreadLogic.MaxDeepLines shouldBe 1
    CatchUpUnreadLogic.MaxLightLines shouldBe 2
    val lines = (1 to 6).toList.map { i =>
      TopicLineGrouper.CandidateLine(
        id = s"L$i",
        lastMessageId = i.toLong,
        lastSenderId = 10L,
        speakers = List("甲"),
        turns = List(s"话$i"),
        isLatest = i == 6,
        mentionsOrQuotesBot = false,
        hasQuestion = false,
        turnCount = 1,
        lastAtMs = i.toLong,
      )
    }
    CatchUpUnreadLogic.takeCandidates(lines).map(_.id) shouldBe List("L3", "L4", "L5", "L6")
  }

  "CatchUpAwayTracker" should "trigger only after 15 minutes back to looking, and pause during wake window" in {
    val tracker = new CatchUpAwayTracker
    val key = "group_1"
    val t0 = 1_000_000L
    tracker.observe(key, periodLooking = false, wakePaused = false, nowMs = t0) shouldBe None
    tracker.observe(key, periodLooking = true, wakePaused = false, nowMs = t0 + 60_000L) shouldBe None

    tracker.observe(key, periodLooking = false, wakePaused = false, nowMs = t0) shouldBe None
    tracker.observe(key, periodLooking = false, wakePaused = true, nowMs = t0 + 60_000L) shouldBe None
    tracker.observe(
      key,
      periodLooking = true,
      wakePaused = false,
      nowMs = t0 + CatchUpUnreadLogic.AwayMinMs,
    ) shouldBe Some(t0)
  }

  it should "treat sleep as away and only catch up after 15 minutes" in {
    val tracker = new CatchUpAwayTracker
    val t0 = 2_000_000L
    tracker.markSleepStart(t0)
    tracker.isSleeping shouldBe true
    tracker.observe("group_2", periodLooking = true, wakePaused = false, nowMs = t0 + 1000L) shouldBe None
    tracker.sleepAwayMs(t0 + CatchUpUnreadLogic.AwayMinMs - 1) should be < CatchUpUnreadLogic.AwayMinMs
    tracker.sleepAwayMs(t0 + CatchUpUnreadLogic.AwayMinMs) shouldBe CatchUpUnreadLogic.AwayMinMs
    tracker.markSleepEnd()
    tracker.isSleeping shouldBe false
  }

  "SleepingStateListener" should "record and observe without chatting, and still send dream replies on @" in {
    val recorded = new AtomicInteger(0)
    val observed = new AtomicInteger(0)
    val dreamed = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(dreamed)
    val atMsg = TestSupport.makeGroupMsg(1L, "[CQ:at,qq=9] 在吗", 10L, 9401L, out)
    val plain = TestSupport.makeGroupMsg(2L, "夜里闲聊一句", 11L, 9401L, out)

    TestSupport.runZio {
      SleepingStateListener.listen(
        atMsg,
        (_: ChatMessage) => ZIO.succeed { recorded.incrementAndGet(); true },
        (_: ChatMessage) => ZIO.succeed { observed.incrementAndGet(); () },
        (ev: ChatMessage) =>
          ZIO.succeed {
            if (ev.message.contains("[CQ:at,qq=9]")) ev.reply("睡着了……")
            ()
          },
      ) *>
        SleepingStateListener.listen(
          plain,
          (_: ChatMessage) => ZIO.succeed { recorded.incrementAndGet(); true },
          (_: ChatMessage) => ZIO.succeed { observed.incrementAndGet(); () },
          (_: ChatMessage) => ZIO.unit,
        )
    }

    recorded.get() shouldBe 2
    observed.get() shouldBe 2
    dreamed.asScala.toList shouldBe List("睡着了……")
  }

  "busy chat" should "still observe incoming messages while skipping chat replies" in {
    val observed = new AtomicInteger(0)
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val allDayBusy = BusyPeriodSettings(
      windows = List(ActivityCalendarLogic.TimeRange(0, 24 * 60)),
      periodMinutes = 20,
      busyRatio = 1.0,
    )
    val busy = scheduleRuntime(() => allDayBusy)
    val svc = new ChatFallbackService(
      client = stubClient(cfg, "不该发出"),
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => new CountingMemory(observed),
      replyGate = () => new OpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq.empty),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(Some("甲")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, _, _, _, _) => ZIO.succeed(Map.empty),
      visionEnabled = () => false,
      busyHours = busy,
      effectiveFrequency = identity,
      nextPercent = () => 0,
      preferredNamesLookup = _ => ZIO.succeed(Map.empty),
    )
    val msg = TestSupport.makeGroupMsg(11L, "忙碌时有人说话", 10L, 9402L, out, timeSeconds = msAt(9, 0) / 1000L)
    TestSupport.runZio {
      svc.maybeReply(msg) *> TestSupport.awaitUntil(observed.get() >= 1, timeoutMs = 2000L)
    }
    observed.get() should be >= 1
    sent.size() shouldBe 0
  }

  "catch-up unread" should "stay silent when the judge skips every line" in {
    val sent = new CopyOnWriteArrayList[String]()
    val llmCalled = new AtomicInteger(0)
    val judged = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9403L
    val t0 = msAt(12, 0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    history.add(rec(1L, "刚才那题怎么做", 101L, 11L, t0 + 1000L, groupId))
    val client = new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): zio.Task[String] = {
        llmCalled.incrementAndGet()
        ZIO.succeed("不该生成")
      }
    }
    val svc = catchUpService(
      cfg,
      client,
      history,
      (_, lines, _, _, _) =>
        ZIO.succeed {
          judged.incrementAndGet()
          lines.map(_.id -> LineAction.Skip).toMap
        },
    )
    val trigger = TestSupport.makeGroupMsg(101L, "刚才那题怎么做", 11L, groupId, out)
    TestSupport.runZio {
      svc.catchUpUnread(ChatInfo(trigger), t0, nowMs = t0 + CatchUpUnreadLogic.AwayMinMs, triggerOpt = Some(trigger))
    }
    judged.get() shouldBe 1
    llmCalled.get() shouldBe 0
    sent.size() shouldBe 0
  }

  it should "reply by topic, keep at most 4 candidates and 3 outbound lines, and not answer every unread" in {
    val sent = new CopyOnWriteArrayList[String]()
    val judgedLines = new AtomicInteger(0)
    val historyLimit = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9404L
    val t0 = msAt(12, 0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    (1 to 10).foreach { i =>
      history.add(
        rec(
          i.toLong,
          s"第${i}件完全不同的事要不要${i}",
          200L + i,
          10L + i,
          t0 + i * 60_000L,
          groupId,
        ),
      )
    }
    val newestFirst = history.asScala.toList.reverse
    val svc = new ChatFallbackService(
      client = stubClient(
        cfg,
        """[L1] 回一
          |[L2] 回二
          |[L3] 回三
          |[L4] 回四""".stripMargin,
      ),
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => new CountingMemory(new AtomicInteger(0)),
      replyGate = () => new OpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = { (_, limit) =>
        historyLimit.set(limit)
        ZIO.succeed(newestFirst)
      },
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(s"用户$sid")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = { (_, lines, _, _, _) =>
        judgedLines.set(lines.size)
        ZIO.succeed(lines.map(l => l.id -> LineAction.Deep(false)).toMap)
      },
      visionEnabled = () => false,
      effectiveFrequency = identity,
      nextPercent = () => 0,
      preferredNamesLookup = _ => ZIO.succeed(Map.empty),
    )
    val last = newestFirst.head
    val trigger = TestSupport.makeGroupMsg(last.messageId, last.message, last.senderId, groupId, out)
    TestSupport.runZio {
      svc.catchUpUnread(
        ChatInfo(trigger),
        t0,
        nowMs = t0 + 11 * 60_000L,
        triggerOpt = Some(trigger),
      ) *> TestSupport.awaitUntil(sent.size() >= 1, timeoutMs = 4000L)
    }
    historyLimit.get() shouldBe CatchUpUnreadLogic.FetchLimit
    judgedLines.get() should be <= 4
    judgedLines.get() should be < 10
    sent.size() should be <= 3
    sent.size() should be >= 1
  }

  it should "run unread detection after a busy slot returns to looking, and after waking from sleep" in {
    val judged = new AtomicInteger(0)
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9405L
    val settings = new AtomicReference[BusyPeriodSettings](alwaysBusyMorning)
    val tracker = new CatchUpAwayTracker
    val busy = scheduleRuntime(() => settings.get())
    val tBusy = msAt(9, 0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    history.add(rec(1L, "忙的时候问一句怎么部署", 301L, 11L, tBusy + 1000L, groupId))
    val trigger = TestSupport.makeGroupMsg(301L, "忙的时候问一句怎么部署", 11L, groupId, out)
    val svc = catchUpService(
      cfg,
      stubClient(cfg, "[L1] 看过了"),
      history,
      (_, lines, _, _, _) =>
        ZIO.succeed {
          judged.incrementAndGet()
          lines.map(_.id -> LineAction.Skip).toMap
        },
      busyHours = busy,
      tracker = tracker,
      recentHistoryNewestFirst = Some(() => history.asScala.toList.reverse),
    )
    val chat = ChatInfo(trigger)

    TestSupport.runZio(svc.pollCatchUpChats(List(chat), tBusy))
    judged.get() shouldBe 0

    settings.set(BusyPeriodSettings.Disabled)
    TestSupport.runZio(svc.pollCatchUpChats(List(chat), tBusy + 10 * 60_000L))
    judged.get() shouldBe 0

    settings.set(alwaysBusyMorning)
    TestSupport.runZio(svc.pollCatchUpChats(List(chat), tBusy))
    settings.set(BusyPeriodSettings.Disabled)
    TestSupport.runZio(svc.pollCatchUpChats(List(chat), tBusy + CatchUpUnreadLogic.AwayMinMs))
    judged.get() shouldBe 1

    judged.set(0)
    tracker.markSleepStart(tBusy)
    TestSupport.runZio(svc.catchUpAfterWakeChats(List(chat), tBusy + 10 * 60_000L))
    judged.get() shouldBe 0

    tracker.markSleepStart(tBusy)
    TestSupport.runZio(svc.catchUpAfterWakeChats(List(chat), tBusy + CatchUpUnreadLogic.AwayMinMs + 1000L))
    judged.get() shouldBe 1
  }
}
