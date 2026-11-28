package o.lartifa.jam.cool.qq.listener.prehandle

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import scala.util.matching.Regex

/**
 * Author: sinar
 * 2020/8/30 02:49
 */
object FuckOffMiniApp extends PreHandleTask("替换小程序跳转") {
  private val RICH_MESSAGE_REGEX_DOC: Regex = """\[CQ:rich,data=\{"app".+?"qqdocurl":"(?<url>.+?)".+]""".r
  private val RICH_MESSAGE_REGEX_JUMP: Regex = """\[CQ:rich,data=\{"app".+?"jumpUrl":"(?<url>.+?)".+]""".r
  private val RICH_MESSAGE_REGEX_XML: Regex = """\[CQ:rich,data=<\?xml.+?url="(?<url>.+?)".+]""".r

  override def execute(event: ChatMessage): Task[Boolean] =
    if (event.message.contains("聊天记录")) {
      ZIO.succeed(false)
    } else {
      val regex =
        if (event.message.contains("qqdocurl")) RICH_MESSAGE_REGEX_DOC
        else if (event.message.contains("<?xml")) RICH_MESSAGE_REGEX_XML
        else RICH_MESSAGE_REGEX_JUMP
      val found = regex.findFirstMatchIn(event.message).exists { result =>
        val url = result.group("url").replaceAll("""\\/""", "\\")
        event.respond(s"小程序地址为：$url")
        true
      }
      if (found) {
        FutureBridge(JamContext.messagePool.recordAPlaceholder(event, "小程序地址解析并发送")).as(true)
      } else {
        ZIO.succeed(true)
      }
    }
}
