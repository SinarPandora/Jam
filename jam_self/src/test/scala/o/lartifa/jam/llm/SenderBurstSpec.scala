package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, ZIO}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

class SenderBurstSpec extends AnyFlatSpec with Matchers {

  private val outbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  private def msg(sender: Long, text: String, id: Long, groupId: Long = 88L): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      time = 0L,
      selfId = 9L,
      messageId = id,
      senderId = sender,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender, nickname = Some(s"用户$sender")),
      outbound = outbound,
    )



  "SenderBurst" should "reset the wait and fire once with both lines" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    val seen = new AtomicReference("")
    val key = SenderBurst.key("group_1", 7L)
    TestSupport.runZio {
      for {
        _ <- burst.offer(key, 60L, SenderBurst.Piece("上一句", 1L), msg(7L, "上一句", 1L, 1L)) { (pieces, _) =>
          ZIO.succeed {
            fired.incrementAndGet()
            seen.set(SenderBurst.join(pieces))
          }
        }
        _ <- burst.offer(key, 60L, SenderBurst.Piece("下一句", 2L), msg(7L, "下一句", 2L, 1L)) { (pieces, _) =>
          ZIO.succeed {
            fired.incrementAndGet()
            seen.set(SenderBurst.join(pieces))
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(180))
      } yield ()
    }
    fired.get() shouldBe 1
    seen.get() shouldBe "上一句\n下一句"
  }

  it should "keep another sender's batch when cancelOthersInChat is not called" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    TestSupport.runZio {
      for {
        _ <- burst.offer(SenderBurst.key("group_1", 7L), 40L, SenderBurst.Piece("甲", 1L), msg(7L, "甲", 1L, 1L)) {
          (_, _) => ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- burst.offer(SenderBurst.key("group_1", 8L), 40L, SenderBurst.Piece("乙", 2L), msg(8L, "乙", 2L, 1L)) {
          (_, _) => ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- ZIO.sleep(Duration.fromMillis(140))
      } yield ()
    }
    fired.get() shouldBe 2
  }

  it should "drop a batch when the same sender is cancelled" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    val key = SenderBurst.key("group_1", 7L)
    TestSupport.runZio {
      for {
        _ <- burst.offer(key, 60L, SenderBurst.Piece("甲", 1L), msg(7L, "甲", 1L, 1L)) { (_, _) =>
          ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- burst.cancel(key)
        _ <- ZIO.sleep(Duration.fromMillis(140))
      } yield ()
    }
    fired.get() shouldBe 0
  }

  it should "extend delay from second message and enforce maxWaitMs cap" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    val seen = new AtomicReference("")
    val key = SenderBurst.key("group_88", 7L)
    val t0 = 1_000_000L
    TestSupport.runZio {
      for {
        _ <- burst.offer(key, 40L, 180L, 600L, SenderBurst.Piece("第一句", 1L), msg(7L, "第一句", 1L), nowMs = t0) {
          (pieces, _, _) =>
            ZIO.succeed {
              fired.incrementAndGet()
              seen.set(SenderBurst.join(pieces))
            }
        }
        _ <- ZIO.sleep(Duration.fromMillis(15))
        _ <- burst.offer(key, 40L, 180L, 600L, SenderBurst.Piece("第二句", 2L), msg(7L, "第二句", 2L), nowMs = t0 + 15L) {
          (pieces, _, _) =>
            ZIO.succeed {
              fired.incrementAndGet()
              seen.set(SenderBurst.join(pieces))
            }
        }
        _ <- ZIO.sleep(Duration.fromMillis(70))
      } yield ()
    }
    // 70ms < 180ms，说明第 2 句确实把窗口拉长了
    fired.get() shouldBe 0
    TestSupport.runZio(ZIO.sleep(Duration.fromMillis(180)))
    fired.get() shouldBe 1
    seen.get() shouldBe "第一句\n第二句"

    // 验证 maxWaitMs 封顶：elapsed >= maxWaitMs 时下一句立即 0ms 触发，不死等
    val capFired = new AtomicInteger(0)
    val capKey = SenderBurst.key("group_88", 8L)
    TestSupport.runZio {
      for {
        _ <- burst.offer(capKey, 200L, 500L, 150L, SenderBurst.Piece("一", 3L), msg(8L, "一", 3L), nowMs = t0) {
          (_, _, _) => ZIO.succeed(capFired.incrementAndGet()).unit
        }
        _ <- burst.offer(capKey, 200L, 500L, 150L, SenderBurst.Piece("二", 4L), msg(8L, "二", 4L), nowMs = t0 + 200L) {
          (_, _, _) => ZIO.succeed(capFired.incrementAndGet()).unit
        }
        _ <- ZIO.sleep(Duration.fromMillis(60))
      } yield ()
    }
    capFired.get() shouldBe 1
  }

  it should "cancel other speakers' normal batches but preserve their immediate short-hail batches" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val normalFired = new AtomicInteger(0)
    val hailFired = new AtomicInteger(0)
    val normalKey = SenderBurst.key("group_88", 1L)
    val hailKey = SenderBurst.key("group_88", 2L)
    TestSupport.runZio {
      for {
        _ <- burst.offer(normalKey, 80L, 80L, 400L, SenderBurst.Piece("普通闲聊", 1L), msg(1L, "普通闲聊", 1L), isImmediate = false) {
          (_, _, _) => ZIO.succeed(normalFired.incrementAndGet()).unit
        }
        _ <- burst.offer(hailKey, 80L, 80L, 400L, SenderBurst.Piece("[CQ:at,qq=9]", 2L), msg(2L, "[CQ:at,qq=9]", 2L), isImmediate = true) {
          (_, _, _) => ZIO.succeed(hailFired.incrementAndGet()).unit
        }
        // 第三个人插话
        _ <- burst.cancelOthersInChat("group_88", 3L)
        _ <- ZIO.sleep(Duration.fromMillis(160))
      } yield ()
    }
    normalFired.get() shouldBe 0
    hailFired.get() shouldBe 1
  }

  it should "preserve immediate flag when short hail is followed by plain text" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val wasImmediate = new AtomicBoolean(false)
    val merged = new AtomicReference("")
    val key = SenderBurst.key("group_88", 10L)
    TestSupport.runZio {
      for {
        _ <- burst.offer(key, 60L, 60L, 300L, SenderBurst.Piece("[CQ:at,qq=9]", 11L), msg(10L, "[CQ:at,qq=9]", 11L), isImmediate = true) {
          (pieces, _, imm) =>
            ZIO.succeed {
              wasImmediate.set(imm)
              merged.set(SenderBurst.join(pieces))
            }
        }
        _ <- burst.offer(key, 60L, 60L, 300L, SenderBurst.Piece("帮我看看群里有几个杯子", 12L), msg(10L, "帮我看看群里有几个杯子", 12L), isImmediate = false) {
          (pieces, _, imm) =>
            ZIO.succeed {
              wasImmediate.set(imm)
              merged.set(SenderBurst.join(pieces))
            }
        }
        _ <- ZIO.sleep(Duration.fromMillis(150))
      } yield ()
    }
    wasImmediate.get() shouldBe true
    merged.get() shouldBe "[CQ:at,qq=9]\n帮我看看群里有几个杯子"
  }

  it should "detect short immediate hail after stripping at and name" in {
    SenderBurst.isShortImmediateHail("[CQ:at,qq=9] 艾尔菲斯", 9L, "艾尔菲斯") shouldBe true
    SenderBurst.isShortImmediateHail("[CQ:at,qq=9] 在吗", 9L, "艾尔菲斯") shouldBe true
    SenderBurst.isShortImmediateHail("[CQ:at,qq=9] 群里有几个杯子", 9L, "艾尔菲斯") shouldBe false
    SenderBurst.isShortImmediateHail("@艾尔菲斯", 9L, "艾尔菲斯") shouldBe true
    SenderBurst.isShortImmediateHail("@艾尔菲斯 在吗", 9L, "艾尔菲斯") shouldBe true
    SenderBurst.isShortImmediateHail("@艾尔菲斯 群里有几个杯子", 9L, "艾尔菲斯") shouldBe false
    SenderBurst.isShortImmediateHail("[CQ:at,qq=9,name=艾尔菲斯] 在吗", 9L, "艾尔菲斯") shouldBe true
    SenderBurst.isShortImmediateHail("[CQ:at,qq=95] 在吗", 9L, "艾尔菲斯") shouldBe false
  }
}
