package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.social.SocialMemoryService
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 夜间整理：就寝后跑社交 / 喜好 / 网感维护，并把推梦素材写成梦推给主人。
 * 推梦选题由话题卡侧提供（刀 3 接入）；无素材时不推。
 */
class LlmDreamService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  social: SocialMemoryService = SocialMemoryService.shared,
  preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  netSense: NetSenseMemoryService = NetSenseMemoryService.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[LlmDreamService])

  def runNightly(): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) {
      ZIO.succeed(logger.debug("夜间做梦跳过：未启用"))
    } else {
      // 推梦 / B·C 区整理仍要 autoDream + reflect 密钥；D 区规则兜底不依赖密钥
      val dreamReady = c.autoDream && !c.resolvedReflectApiKey.isBlank
      for {
        _ <- {
          val d = netSense.runNightlyMaintenance()
          if (dreamReady)
            social.runNightlyMaintenance() *> preference.runNightlyMaintenance() *> d
          else d
        }
        // 刀 2：旧事件摘要 / 人物笔记路径已删；推梦选题等刀 3，本阶段素材为空则不推
        logs <-
          if (!dreamReady)
            ZIO.succeed(logger.debug("夜间做梦跳过推送：未开做梦或无密钥")).as(Nil: List[String])
          else
            ZIO.succeed(Nil: List[String])
        _ <- if (dreamReady) pushDream(logs, c) else ZIO.unit
      } yield ()
    }
  }

  private[llm] def pushDream(logs: List[String], c: LlmChatConfig): Task[Unit] = {
    val usable = logs.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty)
      ZIO.succeed(logger.debug("夜间做梦：无可述片段，不推送"))
    else {
      val prompt = DreamNarrative.buildPrompt(usable, c.dreamPrompt)
      client
        .complete(
          prompt.system,
          prompt.user,
          webSearch = false,
          reflect = true,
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
