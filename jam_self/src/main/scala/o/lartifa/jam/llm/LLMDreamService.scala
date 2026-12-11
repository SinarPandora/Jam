package o.lartifa.jam.llm

import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.llm.memory.NoonMemorySettings
import o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.social.SocialMemoryService
import o.lartifa.jam.llm.memory.topic_card.{DreamDayBoundary, DreamTopicPickService}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import java.time.ZonedDateTime

/**
 * 夜间整理：就寝后跑社交 / 喜好 / 网感维护；推梦素材只来自话题卡侧选题，写成梦后推一次。
 * 中午另有 [[runNoon]]：轻量维护、不推梦、不碰睡眠模式。
 */
class LLMDreamService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  social: SocialMemoryService = SocialMemoryService.shared,
  preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  netSense: NetSenseMemoryService = NetSenseMemoryService.shared,
  topicPicker: DreamTopicPickService = DreamTopicPickService.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  noonCfg: () => NoonMemorySettings = () => NoonMemorySettings.load(),
) {
  private def debug(msg: String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[LLMDreamService]).debug(msg))
    catch { case _: Throwable => () }

  def runNightly(): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) {
      ZIO.succeed(debug("夜间做梦跳过：未启用"))
    } else {
      val chats = LLMChatSessionGate.snapshot.flatMap(ChatInfo.parseKey)
      // 推梦 / B·C 区整理仍要 autoDream + reflect 密钥；D 区规则兜底不依赖密钥
      val dreamReady = c.autoDream && !c.resolvedReflectApiKey.isBlank
      for {
        _ <- {
          val d = netSense.runNightlyMaintenance()
          if (dreamReady)
            social.runNightlyMaintenance() *> preference.runNightlyMaintenance() *> d
          else d
        }
        logs <-
          if (!dreamReady)
            ZIO.succeed(debug("夜间做梦跳过推送：未开做梦或无密钥")).as(Nil: List[String])
          else pickDreamMaterials(chats, c)
        _ <- if (dreamReady) pushDream(logs, c) else ZIO.unit
      } yield ()
    }
  }

  /**
   * 中午轻量记忆整理：社交规则折叠/裁剪/过期、喜好衰减、网感近窗提炼；不推梦、不通知主人。
   */
  def runNoon(): Task[Unit] = {
    val c = cfg()
    val noon = noonCfg()
    if (!c.enabled) {
      ZIO.succeed(debug("中午记忆整理跳过：闲聊未启用"))
    } else if (!noon.enabled) {
      ZIO.succeed(debug("中午记忆整理跳过：配置关闭"))
    } else {
      social.runLightMaintenance() *>
        preference.runNightlyMaintenance() *>
        netSense.runNoonMaintenance(noon.windowHours)
    }
  }

  private def pickDreamMaterials(chats: Seq[ChatInfo], c: LLMChatConfig): Task[List[String]] = {
    val zone = DreamDayBoundary.zoneOf(c.dreamDayBoundaryZone)
    val sleepAt = ZonedDateTime.now(zone)
    topicPicker
      .pickDreamLines(chats, Some(sleepAt))
      .catchAll { err =>
        ZIO.succeed(debug(s"推梦选题失败：${err.getMessage}")).as(Nil: List[String])
      }
  }

  private[llm] def pushDream(logs: List[String], c: LLMChatConfig): Task[Unit] = {
    val usable = logs.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty)
      ZIO.succeed(debug("夜间做梦：无可述片段，不推送"))
    else {
      val prompt = DreamNarrative.buildPrompt(usable, c.dreamPrompt)
      client
        .completeAs(
          "dream",
          prompt.system,
          prompt.user,
          webSearch = false,
          reflect = true,
        )
        .map(DreamNarrative.sanitizeDream(_))
        .flatMap { dream =>
          if (dream.isEmpty) ZIO.succeed(debug("梦境为空，跳过推送"))
          else
            ZIO.attempt {
              MasterUtil.notifyMaster(s"%s，我刚才梦见：\n$dream")
            }.unit
        }
        .catchAllCause { cause =>
          val msg =
            cause.failureOption
              .orElse(cause.dieOption.collect { case t: Throwable => t })
              .map(_.getMessage)
              .getOrElse(cause.prettyPrint.take(200))
          ZIO.succeed(debug(s"梦境生成失败：$msg"))
        }
    }
  }
}

object LLMDreamService {
  val shared: LLMDreamService = new LLMDreamService()
}
