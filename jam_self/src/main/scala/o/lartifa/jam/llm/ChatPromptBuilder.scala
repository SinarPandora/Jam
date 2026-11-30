package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.ChatMessage

/**
 * 组装闲聊 prompt（照 MaiBot「短口语、只输出正文」思路自写，不抄其模板）。
 */
object ChatPromptBuilder {

  final case class BuiltPrompt(system: String, user: String)

  def build(
    persona: String,
    history: Seq[MessageRecord],
    current: ChatMessage,
    botSelfId: Long,
    personNote: Option[String] = None,
    expressionHabits: String = "",
    jargonHints: String = "",
    focusContext: String = "",
    webSearch: Boolean = false,
    vision: Boolean = false,
    currentTextOverride: Option[String] = None,
  ): BuiltPrompt = {
    val noteBlock = optionalBlock("关于当前说话的人，你还记得：", personNote.getOrElse(""))
    val exprBlock = optionalBlock("你可以参考这些说话习惯：", expressionHabits)
    val jargonBlock = optionalBlock("聊天里可能用到的黑话：", jargonHints)
    val focusBlock = optionalBlock("你同时还在关注这些关联会话的近况：", focusContext)
    val searchRule =
      if (webSearch)
        "\n- 需要最新事实时可以搜索；搜完也要短说，不要贴长链接或列点"
      else ""
    val visionRule =
      if (vision)
        "\n- 本条附带的图片请结合内容短评；看不清就当没看到，不要编细节"
      else ""
    val system =
      s"""$persona
         |$noteBlock$exprBlock$jargonBlock$focusBlock
         |规则：
         |- 用日常口语回复，1～2 句短句即可
         |- 一次只接一个话题
         |- 不要 markdown，不要列表，不要前后缀说明
         |- 只输出你要说的话$searchRule$visionRule
         |""".stripMargin.trim

    val lines = history.reverseIterator.map(formatRecord(_, botSelfId)).toList
    val dialogue =
      if (lines.isEmpty) "(暂无更早的聊天记录)"
      else lines.mkString("\n")
    val justSaid = currentTextOverride.getOrElse(Option(current.message).getOrElse(""))
    val user =
      s"""下面是最近的聊天：
         |$dialogue
         |
         |对方刚说：$justSaid
         |现在，你说：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  private def optionalBlock(title: String, body: String): String = {
    val text = Option(body).map(_.trim).filter(_.nonEmpty)
    text.map(t => s"\n$title\n$t\n").getOrElse("")
  }

  private def formatRecord(record: MessageRecord, botSelfId: Long): String = {
    val who =
      if (record.senderId == botSelfId) "你"
      else s"用户${record.senderId}"
    val text = Option(record.message).getOrElse("").replace('\n', ' ').trim
    val clipped = if (text.length > 200) text.take(200) + "…" else text
    s"$who：$clipped"
  }
}
