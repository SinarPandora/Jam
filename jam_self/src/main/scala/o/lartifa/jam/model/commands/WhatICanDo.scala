package o.lartifa.jam.model.commands

import o.lartifa.jam.cool.qq.listener.MsgMatchers
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import zio.{Task, ZIO}
import scala.util.Random

/**
 * "展示果酱可以做什么" 指令
 *
 * Author: sinar
 * 2020/11/15 22:06
 */
object WhatICanDo extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt {
      val ChatInfo(chatType, chatId) = ChatInfo(context.eventMessage)
      val matchers: Seq[ContentMatcher] = (MsgMatchers.custom.get()
        .getOrElse(chatType, Map())
        .getOrElse(chatId, List()) ++ MsgMatchers.global.get())
        .filterNot(_.`type` == ContentMatcher.REGEX)
      val idx = Random.nextInt(matchers.size)
      matchers(idx)
    }.flatMap { matcher =>
      matcher.intro.flatMap { intro =>
        ZIO.attempt {
          reply(
            s"""你可以尝试$intro
               |------------------------
               |注意，某些功能：
               |1. 可能是概率触发的
               |2. 可能是为指定群定制的""".stripMargin,
          )
        }
      }
    }
}