package o.lartifa.jam.onebot.domain

/**
 * ChatMessage 不可变更新辅助。
 */
object ChatMessages {

  /** 替换可读正文；默认保留原 rawMessage（便于对照 CQ）。 */
  def withMessage(
    event: ChatMessage,
    message: String,
    rawMessage: Option[String] = None,
  ): ChatMessage =
    event match {
      case p: PrivateMessage =>
        p.copy(message = message, rawMessage = rawMessage.getOrElse(p.rawMessage))
      case g: GroupMessage =>
        g.copy(message = message, rawMessage = rawMessage.getOrElse(g.rawMessage))
    }
}
