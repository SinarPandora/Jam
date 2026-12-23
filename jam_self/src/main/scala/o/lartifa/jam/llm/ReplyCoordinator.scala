package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, UIO, ZIO}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private[llm] final case class ReplyToken(gen: Long, humanSeq: Option[Long] = None)
private[llm] final case class PendingAfterThink(chatKey: String, event: ChatMessage, hasImmediate: Boolean)

/**
 * 同一会话内多条回复的占位、代际作废与打断协调。
 *
 * - `immediate_only`（默认）：普通回复一旦通过裁判开始生成或打字等待，只允许私聊 / @ / 点名打断。
 * - `newer_approved`：只有同样通过裁判的新回复才顶掉上一句未发出的回复；被裁判拒掉的闲聊不打断。
 * - `lull`（冷场补话）：只要期间任何人类开口就作废并立即让出占位。
 * - `wait_for_think`：有深度思考（`deepThink`）在进行时，同会话后续触发先挂起不发，等思考发出或失败后再异步重跑。
 */
private[llm] final class ReplyCoordinator(
  debouncer: ChatDebouncer,
  onAfterThink: PendingAfterThink => Task[Unit] = _ => ZIO.unit,
) {

  private final class ChatReplyState {
    var gen: Long = 0L
    var activeGen: Option[Long] = None
    var activeIsLull: Boolean = false
    var activeIsDeep: Boolean = false
    var activeSinceMs: Long = 0L
    var pendingAfterThink: Option[PendingAfterThink] = None
    var humanSeq: Long = 0L
  }

  private def occupy(s: ChatReplyState, g: Long, lull: Boolean, deep: Boolean): Unit = {
    s.activeGen = Some(g)
    s.activeIsLull = lull
    s.activeIsDeep = deep
    s.activeSinceMs = System.currentTimeMillis()
  }

  private def clearActive(s: ChatReplyState): Unit = {
    s.activeGen = None
    s.activeIsLull = false
    s.activeIsDeep = false
    s.activeSinceMs = 0L
  }

  private val states = new ConcurrentHashMap[String, ChatReplyState]()

  private def stateFor(chatKey: String): ChatReplyState =
    states.computeIfAbsent(chatKey, _ => new ChatReplyState())

  def sendKey(chatKey: String): String = s"send:$chatKey"

  /** 记录一次人类发言；若当前占着坑的是静音补话，立即清掉占位并取消待发。 */
  def noteHuman(chatKey: String): Task[Unit] = {
    val wasLull = ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        s.humanSeq += 1
        val lull = s.activeIsLull
        if (lull) clearActive(s)
        lull
      }
    }
    wasLull.flatMap {
      case true  => debouncer.cancel(sendKey(chatKey))
      case false => ZIO.unit
    }
  }

  def isBusy(chatKey: String): UIO[Boolean] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        s.activeGen.isDefined
      }
    }

  /** 当前占坑已持续多久；没占坑时为 0。只给跳过日志用，不参与判决。 */
  def busyElapsedMs(chatKey: String): UIO[Long] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        if (s.activeGen.isDefined && s.activeSinceMs > 0L)
          math.max(0L, System.currentTimeMillis() - s.activeSinceMs)
        else 0L
      }
    }

  def isDeepThinking(chatKey: String): UIO[Boolean] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        s.activeGen.isDefined && s.activeIsDeep
      }
    }

  /**
   * 若当前会话正在进行深度思考，则挂起本次触发并保留待重跑信号（优先保留 @ / 点名 / 私聊），
   * 返回 true；若思考已结束则返回 false。
   */
  def deferDuringThink(chatKey: String, event: ChatMessage, immediate: Boolean): UIO[Boolean] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        if (s.activeGen.isDefined && s.activeIsDeep) {
          val next = s.pendingAfterThink match {
            case Some(prev) if prev.hasImmediate && !immediate => prev
            case _                                             => PendingAfterThink(chatKey, event, immediate)
          }
          s.pendingAfterThink = Some(next)
          true
        } else {
          false
        }
      }
    }

  /** 点名 / @ / 私聊：无条件顶掉当前未发出的回复并占住坑位。 */
  def beginImmediate(chatKey: String): Task[ReplyToken] =
    tryBeginImmediate(chatKey, isDeep = false, waitForThink = false).map(_.getOrElse(ReplyToken(0L)))

  /**
   * 点名 / @ / 私聊申请占坑：
   * 若 `waitForThink = true` 且当前正有深度思考在进行，则不打断并返回 None；
   * 否则顶掉旧的未发出回复并返回新 token。
   */
  def tryBeginImmediate(
    chatKey: String,
    isDeep: Boolean = false,
    waitForThink: Boolean = false,
  ): Task[Option[ReplyToken]] =
    ZIO
      .succeed {
        val s = stateFor(chatKey)
        s.synchronized {
          if (waitForThink && s.activeGen.isDefined && s.activeIsDeep) None
          else {
            s.gen += 1
            val g = s.gen
            occupy(s, g, lull = false, deep = isDeep)
            s.pendingAfterThink = None
            Some(ReplyToken(g))
          }
        }
      }
      .flatMap {
        case some @ Some(_) => debouncer.cancel(sendKey(chatKey)).as(some)
        case None           => ZIO.succeed(None)
      }

  /**
   * 普通群聊通过裁判后申请开始生成：
   * - 若 `waitForThink = true` 且正在深度思考，无论哪种打断模式都返回 None（不打断）
   * - `immediate_only`：若当前已有回复在生成或打字等待，返回 None（不打断旧回复）
   * - `newer_approved`：顶掉旧的未发出回复，返回新 token
   */
  def tryBeginNormal(
    chatKey: String,
    interruptMode: String,
    isDeep: Boolean = false,
    waitForThink: Boolean = false,
  ): Task[Option[ReplyToken]] =
    interruptMode match {
      case LLMChatConfig.ReplyInterruptNewerApproved =>
        tryBeginImmediate(chatKey, isDeep = isDeep, waitForThink = waitForThink)
      case _ =>
        ZIO.succeed {
          val s = stateFor(chatKey)
          s.synchronized {
            if (s.activeGen.isDefined) None
            else {
              s.gen += 1
              val g = s.gen
              occupy(s, g, lull = false, deep = isDeep)
              Some(ReplyToken(g))
            }
          }
        }
    }

  def snapshotForLull(chatKey: String): UIO[(Long, Long)] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        (s.gen, s.humanSeq)
      }
    }

  /** 仅当快照之后既没有人类发言也没有更新的回复占位时，才允许进入静音补话生成。 */
  def tryBeginLull(
    chatKey: String,
    seenGen: Long,
    seenHumanSeq: Long,
    isDeep: Boolean = false,
  ): UIO[Option[ReplyToken]] =
    ZIO.succeed {
      val s = stateFor(chatKey)
      s.synchronized {
        if (s.gen != seenGen || s.humanSeq != seenHumanSeq || s.activeGen.isDefined) None
        else {
          s.gen += 1
          val g = s.gen
          occupy(s, g, lull = true, deep = isDeep)
          Some(ReplyToken(g, Some(seenHumanSeq)))
        }
      }
    }

  def stillCurrent(chatKey: String, token: Option[ReplyToken]): Boolean =
    token.forall { t =>
      val s = stateFor(chatKey)
      s.synchronized {
        s.gen == t.gen && t.humanSeq.forall(_ == s.humanSeq)
      }
    }

  def releaseActive(chatKey: String, token: Option[ReplyToken]): UIO[Unit] =
    token match {
      case None => ZIO.unit
      case Some(t) =>
        ZIO
          .succeed {
            val s = stateFor(chatKey)
            s.synchronized {
              if (s.activeGen.contains(t.gen)) {
                val wasDeep = s.activeIsDeep
                clearActive(s)
                if (wasDeep) {
                  val pending = s.pendingAfterThink
                  s.pendingAfterThink = None
                  pending
                } else None
              } else None
            }
          }
          .flatMap {
            case Some(pending) => onAfterThink(pending).ignore.forkDaemon.unit
            case None          => ZIO.unit
          }
    }

  /**
   * 运行一段带占位的生成任务：
   * 若生成过程中成功把接力棒交给了 `scheduleSend`，则改由待发任务在发送/结束时释放占位；
   * 否则（空回复、复读丢弃、被取消、异常）在生成结束时释放占位。
   */
  def runWithRelease(chatKey: String, token: Option[ReplyToken])(
    build: ReplySendHandoff => Task[Unit],
  ): Task[Unit] = {
    val handoff = new ReplySendHandoff(this, chatKey, token)
    build(handoff).ensuring(
      ZIO.unlessZIO(ZIO.succeed(handoff.wasHandedOff))(releaseActive(chatKey, token)).unit,
    )
  }
}

private[llm] final class ReplySendHandoff(
  coordinator: ReplyCoordinator,
  chatKey: String,
  token: Option[ReplyToken],
) {
  private val handedOff = new AtomicBoolean(false)

  def wasHandedOff: Boolean = handedOff.get()

  def scheduleSend(debouncer: ChatDebouncer, delayMs: Long)(sendEffect: Task[Unit]): Task[Unit] =
    ZIO.uninterruptible {
      val wrapped = sendEffect.ensuring(coordinator.releaseActive(chatKey, token))
      debouncer.schedule(coordinator.sendKey(chatKey), delayMs)(wrapped).tap { _ =>
        ZIO.succeed(handedOff.set(true))
      }
    }
}
