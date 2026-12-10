package o.lartifa.jam.llm

import zio.Task

/**
 * LLM 闲聊全局看图开关：默认关，主人 `!开看图` / `!关看图` 控制。
 * 打开后把当前这句和最近聊天里的图送给模型（DeepSeek flash vision）。
 */
object LLMVisionGate {

  val PersistKey: String = "Llm_Vision_Enabled"

  private val gate = new BooleanPersistGate(PersistKey, "闲聊看图")

  def load(): Task[Unit] = gate.load()

  def isEnabled: Boolean = gate.isEnabled

  def enable(): Task[Unit] = gate.enable()

  def disable(): Task[Unit] = gate.disable()

  /** 测试 / 解析持久化串：true/1/on/yes → 开 */
  def parsePersisted(raw: String): Boolean = BooleanPersistGate.parsePersisted(raw)
}
