package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Runtime, Task, Unsafe, ZIO}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

class SenderBurstSpec extends AnyFlatSpec with Matchers {

  private val outbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  private def message(id: Long, text: String, sender: Long): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 123L,
      sender = SenderInfo(sender),
      outbound = outbound,
    )

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "SenderBurst" should "reset the wait and fire once with both lines" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    val seen = new AtomicReference("")
    val key = SenderBurst.key("group_1", 7L)
    run {
      for {
        _ <- burst.offer(key, 80L, SenderBurst.Piece("上一句", 1L), message(1L, "上一句", 7L)) { (pieces, _) =>
          ZIO.succeed {
            fired.incrementAndGet()
            seen.set(SenderBurst.join(pieces))
          }
        }
        _ <- burst.offer(key, 80L, SenderBurst.Piece("下一句", 2L), message(2L, "下一句", 7L)) { (pieces, _) =>
          ZIO.succeed {
            fired.incrementAndGet()
            seen.set(SenderBurst.join(pieces))
          }
        }
        _ <- ZIO.sleep(zio.Duration.fromMillis(200))
      } yield ()
    }
    fired.get() shouldBe 1
    seen.get() shouldBe "上一句\n下一句"
  }

  it should "keep another sender's batch" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    run {
      for {
        _ <- burst.offer(SenderBurst.key("group_1", 7L), 40L, SenderBurst.Piece("甲", 1L), message(1L, "甲", 7L)) {
          (_, _) => ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- burst.offer(SenderBurst.key("group_1", 8L), 40L, SenderBurst.Piece("乙", 2L), message(2L, "乙", 8L)) {
          (_, _) => ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- ZIO.sleep(zio.Duration.fromMillis(120))
      } yield ()
    }
    fired.get() shouldBe 2
  }

  it should "drop a batch when the same sender is cancelled" in {
    val burst = new SenderBurst(new ChatDebouncer())
    val fired = new AtomicInteger(0)
    val key = SenderBurst.key("group_1", 7L)
    run {
      for {
        _ <- burst.offer(key, 80L, SenderBurst.Piece("甲", 1L), message(1L, "甲", 7L)) { (_, _) =>
          ZIO.succeed(fired.incrementAndGet()).unit
        }
        _ <- burst.cancel(key)
        _ <- ZIO.sleep(zio.Duration.fromMillis(140))
      } yield ()
    }
    fired.get() shouldBe 0
  }
}
