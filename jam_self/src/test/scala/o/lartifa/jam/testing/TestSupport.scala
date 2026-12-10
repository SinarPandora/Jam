package o.lartifa.jam.testing

import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import zio.{Duration, Runtime, Task, Unsafe, ZIO}

import java.util.concurrent.TimeoutException

/**
 * 测试里反复粘贴的三块：跑 ZIO、等到条件成立、造一条群消息。
 * 等待超时必须失败，不能当成成功返回。
 */
object TestSupport {

  /** 同步跑完一个 ZIO。失败时抛出 FiberFailure，和原先多数测试一致。 */
  def runZio[E <: Throwable, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }

  def awaitUntil(cond: => Boolean, timeoutMs: Long = 2500L): Task[Unit] = {
    val start = System.currentTimeMillis()
    def loop: Task[Unit] =
      if (cond) ZIO.unit
      else if (System.currentTimeMillis() - start >= timeoutMs)
        ZIO.fail(new TimeoutException(s"等待条件超时（${timeoutMs}ms）"))
      else ZIO.sleep(Duration.fromMillis(10)) *> loop
    loop
  }

  def makeGroupMsg(
    id: Long,
    text: String,
    sender: Long,
    groupId: Long,
    out: OutboundGateway,
    timeSeconds: Long = 1L,
    nickname: Option[String] = None,
  ): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = 9L,
      time = timeSeconds,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender, nickname = nickname),
      outbound = out,
    )
}
