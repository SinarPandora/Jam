package o.lartifa.jam.llm

import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * LLM 闲聊全局网络搜索开关：默认关，主人 `!开搜索` / `!关搜索` 控制。
 * 持久化键与 BanList / 会话白名单同套路。
 */
object LlmWebSearchGate {

  val PersistKey: String = "Llm_Web_Search_Enabled"

  @volatile private var enabled: Boolean = false

  def load(): Task[Unit] =
    JamContext.variablePool
      .getOrElseUpdate(PersistKey, "false")
      .map { raw =>
        enabled = parsePersisted(raw)
        JamContext.loggerFactory
          .get()
          .system
          .log(s"闲聊网络搜索：${if (enabled) "开" else "关"}")
      }

  def isEnabled: Boolean = enabled

  def enable(): Task[Unit] =
    ZIO.succeed { enabled = true } *> persist()

  def disable(): Task[Unit] =
    ZIO.succeed { enabled = false } *> persist()

  /** 测试 / 解析持久化串：true/1/on/yes → 开 */
  def parsePersisted(raw: String): Boolean =
    Option(raw).map(_.trim.toLowerCase).exists {
      case "true" | "1" | "on" | "yes" | "开" => true
      case _                                  => false
    }

  private def persist(): Task[Unit] =
    JamContext.variablePool
      .updateOrElseSet(PersistKey, if (enabled) "true" else "false")
      .unit
}
