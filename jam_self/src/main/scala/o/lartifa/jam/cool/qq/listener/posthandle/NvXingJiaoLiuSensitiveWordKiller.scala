package o.lartifa.jam.cool.qq.listener.posthandle

import o.lartifa.jam.common.util.TriBoolValue
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage}
import o.lartifa.jam.plugins.nv_xing_jiao_liu.SensitiveWordKiller
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import java.util.concurrent.TimeUnit
import scala.util.matching.Regex

/**
 * 女性♂交流同人功能
 * 在群里抓取聊天内容并分析拼音，如果存在敏感词则每个词禁言一分钟
 *
 * Author: sinar
 * 2024/11/24 21:26
 */
object NvXingJiaoLiuSensitiveWordKiller extends PostHandleTask("女性♂交流", TriBoolValue.Both) {
  private val Day_29_Seconds = 2_505_600
  private val QQAt: Regex = """\[CQ:at,qq=(?<qq>[0-9]+)(?:,[^\]]*)?]""".r

  override def execute(event: ChatMessage, contextOpt: Option[CommandExecuteContext]): Task[Unit] =
    event match {
      case message: GroupMessage =>
        for {
          result <- JamContext.variablePool.get(s"Group_${message.groupId}_NXJL_Enabled")
          _ <-
            if (result.exists(_.toBoolean)) {
              val mentions = QQAt
                .findAllMatchIn(event.message)
                .map(_.group("qq"))
                .map(it => JamContext.apiClient.getGroupMemberInfo(message.groupId, it.toLong).map(_.card).getOrElse(""))
                .mkString
              val words = SensitiveWordKiller.matching(mentions + event.message)
              if (words.nonEmpty) {
                val now = System.currentTimeMillis()
                var reply =
                  s"${Cq.At(event.senderId)}\n⚠️发现：${words.mkString("，")}${if (words.sizeIs > 1) s"\n${words.size}连击！" else ""}"
                for {
                  lastActive <- JamContext.variablePool.get(s"Group_${message.groupId}_NXJL_${message.senderId}_ACTIVE").map(_.map(_.toLong))
                  _ = lastActive match {
                    case Some(timestamp) =>
                      if (TimeUnit.MILLISECONDS.toMinutes(now - timestamp) < 2) {
                        val banTime = if (words.size >= 22) Day_29_Seconds else 60 * math.pow(2, words.size).toInt
                        JamContext.apiClient.setGroupBan(message.groupId, message.senderId, banTime)
                        reply += s"\n屡教不改！\n本功能由「言阅姬」提供"
                      } else {
                        reply += "\n「好不知廉耻！！」\n本功能由「言阅姬」提供"
                      }
                    case None => reply += "\n你没有注意到吗\n本功能由「言阅姬」提供"
                  }
                  _ <- ZIO.attempt(event.respond(reply))
                  _ <- JamContext.variablePool.updateOrElseSet(
                    s"Group_${message.groupId}_NXJL_${message.senderId}_ACTIVE",
                    now.toString,
                  )
                } yield ()
              } else ZIO.unit
            } else ZIO.unit
        } yield ()
      case _ => ZIO.unit
    }
}