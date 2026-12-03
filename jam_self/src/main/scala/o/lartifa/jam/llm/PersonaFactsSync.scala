package o.lartifa.jam.llm

import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.pool.{JamContext, PersonaFactsPool}
import zio.{Task, ZIO}

/**
 * 把「2. 详细设定.txt」切成行并写入 persona_facts 向量表。
 * 同时抽取喜欢/讨厌条目同步到 C 区先天喜好底盘。
 * 在配置 reload / 启动后调用；无 embedding 时清空表，避免旧向量误召。
 */
object PersonaFactsSync {

  private def debug(msg: String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(getClass).debug(msg))
    catch { case _: Throwable => () }

  /** 解析设定原文：一行一条；跳过空行、# 注释、【章节】标题行。 */
  private[llm] def parseLines(raw: String): Seq[String] =
    Option(raw).getOrElse("")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(_.startsWith("#"))
      .filterNot(line => line.startsWith("【") && line.endsWith("】"))
      .map(_.take(400))
      .toSeq
      .distinct

  def sync(
    cfg: LlmChatConfig,
    pool: PersonaFactsPool = PersonaFactsPool.shared,
    preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  ): Task[Unit] = {
    val lines = parseLines(cfg.personaFactsText)
    val personaSync =
      if (cfg.embeddingModel.isBlank) {
        pool.clearAll().zipLeft(
          ZIO.succeed(debug("persona_facts：未配置 embedding_model，已清空向量表")),
        )
      } else if (lines.isEmpty) {
        pool.clearAll().zipLeft(
          ZIO.succeed(debug("persona_facts：详细设定为空，已清空向量表")),
        )
      } else {
        val embedder = OpenAiEmbeddingClient.shared
        for {
          pairs <- ZIO.foreach(lines) { line =>
            embedder.embed(line).map(vec => line -> PgVectorLiteral.fromFloats(vec))
          }
          _ <- pool.replaceAll(pairs)
          _ <- ZIO.succeed(debug(s"persona_facts：已重嵌入 ${pairs.size} 条设定"))
        } yield ()
      }
    for {
      _ <- personaSync.catchAll { err =>
        ZIO.succeed(debug(s"persona_facts 同步失败（不影响先天喜好）：${err.getMessage}"))
      }
      n <- preference.syncInnateFromPersona(cfg.personaFactsText)
      _ <- ZIO.succeed(if (n > 0) debug(s"bot_preferences：已同步 $n 条先天喜好") else ())
    } yield ()
  }

  /** `!R` / 配置热加载后异步同步；ZIO 未装好时跳过。 */
  def scheduleAfterReload(): Unit = {
    if (!JamContext.isZioRuntimeInstalled) return
    val cfg =
      try LlmChatConfig.config
      catch { case _: Throwable => return }
    JamContext.forkDaemonZIO {
      sync(cfg).catchAll { err =>
        ZIO.succeed(debug(s"persona_facts 同步失败：${err.getMessage}"))
      }
    }
    ()
  }
}
