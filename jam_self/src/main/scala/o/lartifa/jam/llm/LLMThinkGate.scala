package o.lartifa.jam.llm

import zio.Task

/**
 * LLM 闲聊全局认真思考开关：默认关，主人 `!开思考` / `!关思考` 控制。
 * 打开后，裁判说「想」时才走反思模型加深回复；不影响记忆整理 / 做梦的思考配置。
 */
object LLMThinkGate {

  val PersistKey: String = "Llm_Think_Enabled"

  private val gate = new BooleanPersistGate(PersistKey, "闲聊思考")

  def load(): Task[Unit] = gate.load()

  def isEnabled: Boolean = gate.isEnabled

  def enable(): Task[Unit] = gate.enable()

  def disable(): Task[Unit] = gate.disable()

  /** 测试 / 解析持久化串：true/1/on/yes → 开 */
  def parsePersisted(raw: String): Boolean = BooleanPersistGate.parsePersisted(raw)
}
