package o.lartifa.jam.llm.gate

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.JamContext
import zio.{Ref, Task, UIO, ZIO}

/**
 * 读会话变量得到日历模式；短 TTL 缓存，避免每条群消息打库。
 */
final class ActivityCalendar(
  loadRaw: (ChatInfo, String) => Task[Option[String]],
  cacheRef: Ref[Map[String, ActivityCalendar.CacheEntry]],
  ttlMs: Long = ActivityCalendar.DefaultTtlMs,
) {

  def modeFor(chat: ChatInfo, nowMs: Long): Task[ActivityCalendarLogic.CalendarMode] = {
    val key = chat.serialize
    cacheRef.get.flatMap { cache =>
      cache.get(key) match {
        case Some(entry) if nowMs - entry.loadedAtMs < ttlMs =>
          ZIO.succeed(entry.mode)
        case _ =>
          reload(chat, nowMs).flatMap { mode =>
            cacheRef.update(_.updated(key, ActivityCalendar.CacheEntry(mode, nowMs))).as(mode)
          }
      }
    }
  }

  /** 测试或 SXDL 改完后可立刻丢缓存。 */
  def invalidate(chatKey: String): UIO[Unit] =
    cacheRef.update(_ - chatKey)

  def invalidateAll: UIO[Unit] =
    cacheRef.set(Map.empty)

  private def reload(chat: ChatInfo, nowMs: Long): Task[ActivityCalendarLogic.CalendarMode] =
    (for {
      mode <- loadRaw(chat, ActivityCalendarLogic.ModeKey)
      ranges <- loadRaw(chat, ActivityCalendarLogic.RangesKey)
    } yield ActivityCalendarLogic.modeOf(mode, ranges))
      .orLogDefault("读取活跃/忙碌日历失败，按未设日历处理", ActivityCalendarLogic.CalendarMode.Unset)
}

object ActivityCalendar {
  val DefaultTtlMs: Long = 30_000L

  final case class CacheEntry(mode: ActivityCalendarLogic.CalendarMode, loadedAtMs: Long)

  def make(
    loadRaw: (ChatInfo, String) => Task[Option[String]] = defaultLoad,
    ttlMs: Long = DefaultTtlMs,
  ): UIO[ActivityCalendar] =
    Ref.make(Map.empty[String, CacheEntry]).map(new ActivityCalendar(loadRaw, _, ttlMs))

  lazy val shared: ActivityCalendar =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make()).getOrThrowFiberFailure()
    }

  /** 生产：按会话 chat_type/chat_id 读 DB 变量（与 SXDL `$vars` 同作用域）。 */
  def defaultLoad(chat: ChatInfo, name: String): Task[Option[String]] =
    JamContext.variablePool.getInChat(chat, name)
}
