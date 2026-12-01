package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatEventSummaryPool, JamContext}
import zio.{Task, ZIO}

/**
 * 夜间 dreaming：就寝后整理开闲聊会话的近期片段 → 事件摘要，并向主人推送梦境。
 * 睡觉时 BotMode 已切走 SXDL/LLM 热路径；此处只跑后台整理。
 */
class LlmDreamService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  eventPool: ChatEventSummaryPool = ChatEventSummaryPool.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[LlmDreamService])

  def runNightly(): Task[Unit] = {
    val c = cfg()
    if (!c.enabled || !c.autoDream || c.apiKey.isBlank) {
      ZIO.succeed(logger.debug("夜间做梦跳过：未启用或无密钥"))
    } else {
      val chats = LlmChatSessionGate.snapshot.flatMap(ChatInfo.parseKey)
      if (chats.isEmpty)
        ZIO.succeed(logger.debug("夜间做梦：无开闲聊会话"))
      else
        for {
          logs <- ZIO.foreach(chats)(maintainChat(_, c)).map(_.flatten)
          _ <- pushDream(logs, c)
        } yield ()
    }
  }

  private def maintainChat(chat: ChatInfo, c: LlmChatConfig): Task[Option[String]] = {
    val take = math.max(4, c.dreamContextSize)
    JamContext.messagePool
      .lastsForChat(chat, take, 1)
      .flatMap { records =>
        val snippets = records.reverseIterator
          .map(r => Option(r.message).map(_.replace('\n', ' ').trim).getOrElse(""))
          .filter(_.nonEmpty)
          .take(take)
          .toList
        if (snippets.isEmpty) ZIO.succeed(None)
        else {
          val prompt =
            EventMemorySummarize.buildPrompt(snippets.map(s => s"记录：$s"), c.eventMemoryPrompt)
          client
            .complete(
              prompt.system,
              prompt.user,
              maxTokensOverride = Some(math.max(60, math.min(160, c.maxTokens * 2))),
              webSearch = false,
            )
            .flatMap { raw =>
              val summary = EventMemorySummarize.sanitizeSummary(raw)
              if (summary.isEmpty) ZIO.succeed(None)
              else
                eventPool.insertSummary(chat, summary).as(Some(s"${chat.serialize}：$summary"))
            }
        }
      }
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"夜间整理 ${chat.serialize} 失败：${err.getMessage}")).as(None)
      }
  }

  private def pushDream(logs: List[String], c: LlmChatConfig): Task[Unit] = {
    val usable = logs.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty)
      ZIO.succeed(logger.debug("夜间做梦：无可述片段，不推送"))
    else {
      val prompt = DreamNarrative.buildPrompt(usable, c.dreamPrompt)
      client
        .complete(
          prompt.system,
          prompt.user,
          maxTokensOverride = Some(math.max(80, math.min(220, c.maxTokens * 2))),
          webSearch = false,
        )
        .map(DreamNarrative.sanitizeDream(_))
        .flatMap { dream =>
          if (dream.isEmpty) ZIO.succeed(logger.debug("梦境为空，跳过推送"))
          else
            ZIO.attempt {
              MasterUtil.notifyMaster(s"%s，我刚才梦见：\n$dream")
            }.unit
        }
        .catchAll { err =>
          ZIO.succeed(logger.debug(s"梦境生成失败：${err.getMessage}"))
        }
    }
  }
}

object LlmDreamService {
  val shared: LlmDreamService = new LlmDreamService()
}
