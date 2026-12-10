package o.lartifa.jam.llm

import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 持久化布尔开关。键名和日志用词由调用方传入，加载、开关、解析相同。
 * 闲聊思考 / 看图 / 网络搜索三个开关共用。
 */
final class BooleanPersistGate(val persistKey: String, logLabel: String) {

  @volatile private var enabled: Boolean = false

  def load(): Task[Unit] =
    JamContext.variablePool
      .getOrElseUpdate(persistKey, "false")
      .map { raw =>
        enabled = BooleanPersistGate.parsePersisted(raw)
        JamContext.loggerFactory
          .get()
          .system
          .log(s"${logLabel}：${if (enabled) "开" else "关"}")
      }

  def isEnabled: Boolean = enabled

  def enable(): Task[Unit] =
    ZIO.succeed { enabled = true } *> persist()

  def disable(): Task[Unit] =
    ZIO.succeed { enabled = false } *> persist()

  private def persist(): Task[Unit] =
    JamContext.variablePool
      .updateOrElseSet(persistKey, if (enabled) "true" else "false")
      .unit
}

object BooleanPersistGate {

  /** true/1/on/yes/开 → 开，其余（含空串）→ 关。 */
  def parsePersisted(raw: String): Boolean =
    Option(raw).map(_.trim.toLowerCase).exists {
      case "true" | "1" | "on" | "yes" | "开" => true
      case _                                  => false
    }
}
