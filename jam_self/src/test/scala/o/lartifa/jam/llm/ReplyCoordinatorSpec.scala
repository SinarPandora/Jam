package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, ZIO}

import java.nio.file.{Files, Paths}
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

class ReplyCoordinatorSpec extends AnyFlatSpec with Matchers {



  "LLMChatConfig.normalizeReplyInterruptMode" should "default unknown values to immediate_only" in {
    LLMChatConfig.normalizeReplyInterruptMode("") shouldBe LLMChatConfig.ReplyInterruptImmediateOnly
    LLMChatConfig.normalizeReplyInterruptMode("unknown") shouldBe LLMChatConfig.ReplyInterruptImmediateOnly
    LLMChatConfig.normalizeReplyInterruptMode("immediate_only") shouldBe LLMChatConfig.ReplyInterruptImmediateOnly
    LLMChatConfig.normalizeReplyInterruptMode("NEWER_APPROVED") shouldBe LLMChatConfig.ReplyInterruptNewerApproved
    LLMChatConfig.normalizeReplyInterruptMode(" newer ") shouldBe LLMChatConfig.ReplyInterruptNewerApproved
  }

  it should "parse reply_interrupt_mode from jam_config.conf as immediate_only by default" in {
    val path = Seq(
      "jam_self/conf/ssdl/config/jam_config.conf",
      "conf/ssdl/config/jam_config.conf",
    ).map(p => Paths.get(p).toAbsolutePath).find(p => Files.isRegularFile(p))
    path shouldBe defined
    val conf = ConfigFactory.parseFile(path.get.toFile).resolve()
    val raw = conf.getString("llm_chat.reply.interrupt_mode")
    LLMChatConfig.normalizeReplyInterruptMode(raw) shouldBe LLMChatConfig.ReplyInterruptImmediateOnly
  }

  "ReplyCoordinator (immediate_only)" should "keep an approved reply alive when chatter arrives" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val sent = new CopyOnWriteArrayList[String]()
    val chat = "group_100"

    TestSupport.runZio {
      for {
        token <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ = token shouldBe defined
        _ <- coord
          .runWithRelease(chat, token) { handoff =>
            handoff.scheduleSend(debouncer, 100L) {
              ZIO.when(coord.stillCurrent(chat, token))(ZIO.succeed(sent.add("reply-1"))).unit
            }
          }
          .forkDaemon
        _ <- ZIO.sleep(Duration.fromMillis(20))
        _ <- coord.noteHuman(chat)
        _ <- coord.noteHuman(chat)
        _ <- ZIO.sleep(Duration.fromMillis(140))
      } yield ()
    }

    sent.asScala.toList shouldBe List("reply-1")
    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  it should "refuse a second normal reply while the first is generating or typing" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val sent = new CopyOnWriteArrayList[String]()
    val chat = "group_101"

    val (secondDuringGen, secondDuringTyping, afterDone) = TestSupport.runZio {
      for {
        t1 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ = t1 shouldBe defined
        busyInside <- coord.isBusy(chat)
        _ = busyInside shouldBe true
        // 阶段一：还在生成中
        t2 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        // 阶段二：进入打字等待中
        _ <- coord.runWithRelease(chat, t1) { handoff =>
          handoff.scheduleSend(debouncer, 100L) {
            ZIO.when(coord.stillCurrent(chat, t1))(ZIO.succeed(sent.add("reply-1"))).unit
          }
        }
        t3 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ <- ZIO.sleep(Duration.fromMillis(140))
        t4 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ <- coord.releaseActive(chat, t4)
      } yield (t2, t3, t4)
    }

    secondDuringGen shouldBe None
    secondDuringTyping shouldBe None
    afterDone shouldBe defined
    sent.asScala.toList shouldBe List("reply-1")
    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  it should "release busy slot when generation ends without scheduling send" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val chat = "group_102"

    TestSupport.runZio {
      for {
        t1 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ <- coord.runWithRelease(chat, t1)(_ => ZIO.fail(new RuntimeException("boom"))).ignore
        busy <- coord.isBusy(chat)
        _ = busy shouldBe false
        t2 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ = t2 shouldBe defined
        _ <- coord.releaseActive(chat, t2)
      } yield ()
    }

    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  it should "let immediate (@/DM/name) interrupt a pending normal reply" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val sent = new CopyOnWriteArrayList[String]()
    val chat = "group_103"

    TestSupport.runZio {
      for {
        t1 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ <- coord.runWithRelease(chat, t1) { handoff =>
          handoff.scheduleSend(debouncer, 150L) {
            ZIO.when(coord.stillCurrent(chat, t1))(ZIO.succeed(sent.add("stale"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(20))
        imm <- coord.beginImmediate(chat)
        _ <- coord.runWithRelease(chat, Some(imm)) { handoff =>
          handoff.scheduleSend(debouncer, 0L) {
            ZIO.when(coord.stillCurrent(chat, Some(imm)))(ZIO.succeed(sent.add("immediate"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(180))
      } yield ()
    }

    sent.asScala.toList shouldBe List("immediate")
    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  "ReplyCoordinator (newer_approved)" should "supersede an unsent reply only when a newer reply is approved" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val sent = new CopyOnWriteArrayList[String]()
    val chat = "group_104"

    TestSupport.runZio {
      for {
        t1 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptNewerApproved)
        _ <- coord.runWithRelease(chat, t1) { handoff =>
          handoff.scheduleSend(debouncer, 150L) {
            ZIO.when(coord.stillCurrent(chat, t1))(ZIO.succeed(sent.add("first"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(20))
        // 纯路人插话（未被裁判通过）不打断
        _ <- coord.noteHuman(chat)
        _ = coord.stillCurrent(chat, t1) shouldBe true
        // 新的已通过裁判的回复才顶掉上一句
        t2 <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptNewerApproved)
        _ = t2 shouldBe defined
        _ <- coord.runWithRelease(chat, t2) { handoff =>
          handoff.scheduleSend(debouncer, 20L) {
            ZIO.when(coord.stillCurrent(chat, t2))(ZIO.succeed(sent.add("second"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(180))
      } yield ()
    }

    sent.asScala.toList shouldBe List("second")
    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  "ReplyCoordinator (lull)" should "abort lull and free busy slot when any human message arrives" in {
    val debouncer = new ChatDebouncer()
    val coord = new ReplyCoordinator(debouncer)
    val sent = new CopyOnWriteArrayList[String]()
    val chat = "group_105"

    val (lateLull, normalAfterHuman) = TestSupport.runZio {
      for {
        snap1 <- coord.snapshotForLull(chat)
        _ <- coord.noteHuman(chat)
        deniedLull <- coord.tryBeginLull(chat, snap1._1, snap1._2)
        snap2 <- coord.snapshotForLull(chat)
        lullTok <- coord.tryBeginLull(chat, snap2._1, snap2._2)
        _ = lullTok shouldBe defined
        _ <- coord.runWithRelease(chat, lullTok) { handoff =>
          handoff.scheduleSend(debouncer, 150L) {
            ZIO.when(coord.stillCurrent(chat, lullTok))(ZIO.succeed(sent.add("lull"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(20))
        _ <- coord.noteHuman(chat)
        busyAfterHuman <- coord.isBusy(chat)
        _ = busyAfterHuman shouldBe false
        norm <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ <- coord.runWithRelease(chat, norm) { handoff =>
          handoff.scheduleSend(debouncer, 10L) {
            ZIO.when(coord.stillCurrent(chat, norm))(ZIO.succeed(sent.add("normal"))).unit
          }
        }
        _ <- ZIO.sleep(Duration.fromMillis(180))
      } yield (deniedLull, norm)
    }

    lateLull shouldBe None
    normalAfterHuman shouldBe defined
    sent.asScala.toList shouldBe List("normal")
    TestSupport.runZio(coord.isBusy(chat)) shouldBe false
  }

  "ReplyCoordinator (wait_for_think)" should "protect active deepThink from immediate and newer_approved preemption and notify onAfterThink once" in {
    val debouncer = new ChatDebouncer()
    val reruns = new CopyOnWriteArrayList[PendingAfterThink]()
    val coord = new ReplyCoordinator(debouncer, onAfterThink = p => ZIO.succeed(reruns.add(p)).unit)
    val chat = "group_106"
    val noopOut = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }
    def msg(id: Long, text: String) = GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = 10L + id,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 106L,
      sender = SenderInfo(10L + id),
      outbound = noopOut,
    )

    val (immBlocked, newerBlocked, deferredBefore, deferredAfter) = TestSupport.runZio {
      for {
        deepTok <- coord.tryBeginNormal(
          chat,
          LLMChatConfig.ReplyInterruptNewerApproved,
          isDeep = true,
          waitForThink = true,
        )
        _ = deepTok shouldBe defined
        _ <- coord.isDeepThinking(chat).map(_ shouldBe true)
        imm <- coord.tryBeginImmediate(chat, isDeep = false, waitForThink = true)
        newer <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptNewerApproved, isDeep = false, waitForThink = true)
        d1 <- coord.deferDuringThink(chat, msg(1L, "普通跟帖1"), immediate = false)
        d2 <- coord.deferDuringThink(chat, msg(2L, "[CQ:at,qq=9] 艾特"), immediate = true)
        d3 <- coord.deferDuringThink(chat, msg(3L, "普通跟帖2"), immediate = false)
        _ = (d1, d2, d3) shouldBe (true, true, true)
        _ <- coord.releaseActive(chat, deepTok)
        _ <- ZIO.sleep(Duration.fromMillis(50))
        _ <- coord.isDeepThinking(chat).map(_ shouldBe false)
        dAfter <- coord.deferDuringThink(chat, msg(4L, "释放后"), immediate = false)
      } yield (imm, newer, d1, dAfter)
    }

    immBlocked shouldBe None
    newerBlocked shouldBe None
    deferredBefore shouldBe true
    deferredAfter shouldBe false
    reruns.asScala.toList.map(p => (p.event.messageId, p.hasImmediate)) shouldBe List((2L, true))
  }

  "ReplyCoordinator busyElapsedMs" should "report how long the current slot has been held and reset after release" in {
    val coord = new ReplyCoordinator(new ChatDebouncer())
    val chat = "group_210"

    val (idle, held, afterWait, afterRelease) = TestSupport.runZio {
      for {
        idle0 <- coord.busyElapsedMs(chat)
        token <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ = token shouldBe defined
        held0 <- coord.busyElapsedMs(chat)
        _ <- ZIO.sleep(Duration.fromMillis(40))
        held1 <- coord.busyElapsedMs(chat)
        _ <- coord.releaseActive(chat, token)
        idle1 <- coord.busyElapsedMs(chat)
      } yield (idle0, held0, held1, idle1)
    }

    idle shouldBe 0L
    held should be >= 0L
    afterWait should be >= 30L
    afterRelease shouldBe 0L
  }

  it should "restart the held timer when an immediate reply takes the slot" in {
    val coord = new ReplyCoordinator(new ChatDebouncer())
    val chat = "group_211"

    val (beforeTake, afterTake) = TestSupport.runZio {
      for {
        first <- coord.tryBeginNormal(chat, LLMChatConfig.ReplyInterruptImmediateOnly)
        _ = first shouldBe defined
        _ <- ZIO.sleep(Duration.fromMillis(40))
        held <- coord.busyElapsedMs(chat)
        taken <- coord.tryBeginImmediate(chat)
        restarted <- coord.busyElapsedMs(chat)
        _ <- coord.releaseActive(chat, taken)
      } yield (held, restarted)
    }

    beforeTake should be >= 30L
    afterTake should be < beforeTake
  }
}
