package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.cool.qq.command.base.MasterEverywhereCommand
import o.lartifa.jam.llm.memory.social.SocialHistoryBackfill
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 主人冷档案口令：历史话题卡回扫补录。
 * 从社交命令文件外移，避免继续顶满行数上限。
 */
private[command] object LLMMasterColdArchiveCommands {

  private[command] object BackfillColdArchive extends MasterEverywhereCommand("补扫冷档案") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] = {
      val head = args.headOption.map(_.trim).filter(_.nonEmpty)
      val onlyQQ: Either[String, Option[Long]] =
        head match {
          case None                                  => Right(None)
          case Some("all") | Some("全部") | Some("*") => Right(None)
          case Some(raw) =>
            LLMMasterSocialCommands.parseQQ(raw).orElse(raw.toLongOption) match {
              case Some(qq) if qq > 0 => Right(Some(qq))
              case _                  => Left("请这样写：补扫冷档案 或 补扫冷档案 QQ号")
            }
        }
      onlyQQ match {
        case Left(msg) => ZIO.succeed(msg)
        case Right(qqOpt) =>
          SocialHistoryBackfill.shared
            .run(onlyQQ = qqOpt)
            .map { r =>
              s"回扫完成：扫描 ${r.scannedCards} 张话题卡，新写入 ${r.writtenFacts} 条冷档案"
            }
            .orLogDefault("补扫冷档案失败", "回扫失败，请稍后再试")
      }
    }
  }

  def commands: List[MasterEverywhereCommand] = List(BackfillColdArchive)
}
