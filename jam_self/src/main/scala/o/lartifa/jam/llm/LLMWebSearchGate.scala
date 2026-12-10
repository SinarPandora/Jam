package o.lartifa.jam.llm

import zio.Task

/**
 * LLM 闲聊全局网络搜索开关：默认关，主人 `!开搜索` / `!关搜索` 控制。
 * 持久化键与 BanList / 会话白名单同套路。
 */
object LLMWebSearchGate {

  val PersistKey: String = "Llm_Web_Search_Enabled"

  private val gate = new BooleanPersistGate(PersistKey, "闲聊网络搜索")

  def load(): Task[Unit] = gate.load()

  def isEnabled: Boolean = gate.isEnabled

  def enable(): Task[Unit] = gate.enable()

  def disable(): Task[Unit] = gate.disable()

  /** 测试 / 解析持久化串：true/1/on/yes → 开 */
  def parsePersisted(raw: String): Boolean = BooleanPersistGate.parsePersisted(raw)
}
