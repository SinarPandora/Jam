package o.lartifa.jam.engine.ssdl.parser

import o.lartifa.jam.common.exception.ParseFailException
import o.lartifa.jam.model.commands.RenderStrTemplate
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.model.patterns.ContentMatcher.Events

import scala.util.Try

/**
 * 捕获器解析器
 *
 * Author: sinar
 * 2021/7/3 22:27
 */
object MatcherParser {
  private val eventNames: Set[String] = {
    import Events.*
    Set(Poke.name, PokeInGroup.name, MemberInc.name,
      MemberDec.name, MemberKick.name, SelfBeKick.name,
      NewGroupHonor.name, NewLuckyDog.name, PrivateRecall.name,
      GroupRecall.name, GroupFileUpload.name, GroupDisband.name,
      GroupAdminSet.name, GroupAdminUnset.name, GroupBan.name, GroupLiftBan.name,
      GroupCard.name, EssenceAdd.name, EssenceDelete.name, GroupTitle.name, GroupName.name,
      FriendAdd.name, ProfileLike.name, EmojiLike.name, InputStatus.name,
      GrayTip.name, OnlineFile.name, BotOffline.name)
  }

  /**
   * 解析捕获器
   *
   * @param string  待解析字符串
   * @param stepId  步骤 ID
   * @param context 解析引擎上下文
   * @return 解析结果
   */
  def parseMatcher(string: String, stepId: Long)(implicit context: ParseEngineContext): Option[(ContentMatcher, String)] = {
    if (string.startsWith("注册前缀为")) parseCommandMatcher(string, stepId)
    else if (string.startsWith("当接收到")) parseEventMatcher(string, stepId)
    else parseMessageMatcher(string, stepId)
  }

  /**
   * 解析消息内容捕获器
   *
   * @param string  待解析字符串
   * @param stepId  步骤 ID
   * @param context 解析引擎上下文
   * @return 解析结果
   */
  private def parseMessageMatcher(string: String, stepId: Long)(implicit context: ParseEngineContext): Option[(ContentMatcher, String)] = {
    import ContentMatcher.Constant
    Patterns.matcherPattern.findFirstMatchIn(string).map(result => {
      val `type`: ContentMatcher.Type = result.group("type") match {
        case Constant.EQUALS => ContentMatcher.EQUALS
        case Constant.CONTAINS => ContentMatcher.CONTAINS
        case Constant.ENDS_WITH => ContentMatcher.ENDS_WITH
        case Constant.STARTS_WITH => ContentMatcher.STARTS_WITH
        case s if s.startsWith(Constant.REGEX) => ContentMatcher.REGEX
      }
      val template = context.getTemplate(result.group("template"))
      if (`type` == ContentMatcher.REGEX) {
        Try(template.template.r.matches("TEST")).getOrElse(throw ParseFailException("提供的正则表达式不正确"))
      }
      (ContentMatcher(stepId, `type`, template), result.group("command"))
    })
  }

  /**
   * 解析带参数指令捕获器
   *
   * @param string  待解析字符串
   * @param stepId  步骤 ID
   * @param context 解析引擎上下文
   * @return 解析结果
   */
  private def parseCommandMatcher(string: String, stepId: Long)(implicit context: ParseEngineContext): Option[(ContentMatcher, String)] = {
    Patterns.commandMatcherPattern.findFirstMatchIn(string).map(result => {
      val prefixes: String = result.group("prefixes")
      val template = context.getTemplate(result.group("template"))
      (ContentMatcher(stepId, template, prefixes.split("[,，]").toList), result.group("command"))
    })
  }

  /**
   * 解析事件捕获器
   *
   * @param string  待解析字符串
   * @param stepId  步骤 ID
   * @param context 解析引擎上下文
   * @return 解析结果
   */
  private def parseEventMatcher(string: String, stepId: Long)(implicit context: ParseEngineContext): Option[(ContentMatcher, String)] = {
    Patterns.eventMatcherPattern.findFirstMatchIn(string).map(result => {
      val eventName = result.group("event")
      if (!eventNames.contains(eventName)) {
        throw ParseFailException(s"绑定了不支持的事件类型：$eventName")
      }
      // 所有支持的事件
      val eventType = eventName match {
        case Events.Poke.name => Events.Poke
        case Events.PokeInGroup.name => Events.PokeInGroup
        case Events.MemberInc.name => Events.MemberInc
        case Events.MemberDec.name => Events.MemberDec
        case Events.MemberKick.name => Events.MemberKick
        case Events.SelfBeKick.name => Events.SelfBeKick
        case Events.NewGroupHonor.name => Events.NewGroupHonor
        case Events.NewLuckyDog.name => Events.NewLuckyDog
        case Events.PrivateRecall.name => Events.PrivateRecall
        case Events.GroupRecall.name => Events.GroupRecall
        case Events.GroupFileUpload.name => Events.GroupFileUpload
        case Events.GroupDisband.name => Events.GroupDisband
        case Events.GroupAdminSet.name => Events.GroupAdminSet
        case Events.GroupAdminUnset.name => Events.GroupAdminUnset
        case Events.GroupBan.name => Events.GroupBan
        case Events.GroupLiftBan.name => Events.GroupLiftBan
        case Events.GroupCard.name => Events.GroupCard
        case Events.EssenceAdd.name => Events.EssenceAdd
        case Events.EssenceDelete.name => Events.EssenceDelete
        case Events.GroupTitle.name => Events.GroupTitle
        case Events.GroupName.name => Events.GroupName
        case Events.FriendAdd.name => Events.FriendAdd
        case Events.ProfileLike.name => Events.ProfileLike
        case Events.EmojiLike.name => Events.EmojiLike
        case Events.InputStatus.name => Events.InputStatus
        case Events.GrayTip.name => Events.GrayTip
        case Events.OnlineFile.name => Events.OnlineFile
        case Events.BotOffline.name => Events.BotOffline
      }
      (ContentMatcher(stepId, ContentMatcher.EVENT(eventType), RenderStrTemplate.Empty), result.group("command"))
    })
  }
}
