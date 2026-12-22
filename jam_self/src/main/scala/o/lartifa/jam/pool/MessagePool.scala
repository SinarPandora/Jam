package o.lartifa.jam.pool

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.{BlocksSql, MessageRecord}
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.plugins.filppic.QQImg
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.UUID
// sql.* 必须放最后：否则会把根包名 zio 盖成 zio.blocks.sql.zio
import zio.blocks.sql.*

/**
 * 全局消息词 / 短期记忆（#43：Blocks SQL + Task，硬切）。
 *
 * Docs: https://zioblocks.com/guides/sql-from-zio.md
 *
 * Author: sinar
 * 2020/1/13 22:11
 */
class MessagePool(transactor: TransactorZIO = BlocksSql.sharedTransactor) {

  /**
   * 记录聊天消息
   *
   * @param message 消息对象
   * @tparam T 消息类型
   * @return 变更结果（true：成功，false：失败）
   */
  def recordMessage[T <: ChatMessage](message: T): Task[Boolean] =
    message match {
      case message: PrivateMessage => recordPrivateMessage(message).map(_ == 1)
      case message: GroupMessage => recordGroupMessage(message, message.groupId).map(_ == 1)
    }

  /**
   * 记录占位符，代表果酱处理过某条消息
   *
   * @param message 消息对象
   * @param content 消息类型
   * @tparam T 消息类型
   * @return 变更结果（true：成功，false：失败）
   */
  def recordAPlaceholder[T <: ChatMessage](message: T, content: String): Task[Boolean] =
    message match {
      case message: PrivateMessage => recordPrivatePlaceholder(message, content).map(_ == 1)
      case message: GroupMessage => recordGroupPlaceholder(message, message.groupId, content).map(_ == 1)
    }

  /**
   * 记下机器人刚说出口的正文，供闲聊和裁判看见「你：…」。
   * 传入 OneBot 回执的 message_id，让别人后续引用机器人发言时能查到原文。
   * 不用占位行：占位会被提示词滤掉。
   */
  def recordBotSaid[T <: ChatMessage](message: T, text: String): Task[Boolean] =
    recordBotSaid(message, text, 0L)

  def recordBotSaid[T <: ChatMessage](message: T, text: String, messageId: Long): Task[Boolean] = {
    val line = Option(text).getOrElse("").trim
    val storedId = if (messageId > 0L) messageId else 0L
    if (line.isEmpty) ZIO.succeed(false)
    else
      message match {
        case message: PrivateMessage => recordPrivateBotSaid(message, line, storedId).map(_ == 1)
        case message: GroupMessage   => recordGroupBotSaid(message, message.groupId, line, storedId).map(_ == 1)
      }
  }

  def previousMessage(implicit context: CommandExecuteContext): Task[Option[MessageRecord]] =
    this.last(2)

  def previousMessage(event: ChatMessage): Task[Option[MessageRecord]] =
    this.last(event, 2)

  @throws[ExecutionException]
  def last(number: Int)(implicit context: CommandExecuteContext): Task[Option[MessageRecord]] =
    this.lasts(1, number).map(_.headOption)

  @throws[ExecutionException]
  def last(event: ChatMessage, number: Int): Task[Option[MessageRecord]] =
    this.lasts(event, 1, number).map(_.headOption)

  @throws[ExecutionException]
  def lasts(take: Int, from: Int)(implicit context: CommandExecuteContext): Task[Seq[MessageRecord]] =
    this.lastMessages(take, from, context.chatInfo)

  @throws[ExecutionException]
  def lasts(event: ChatMessage, take: Int, from: Int): Task[Seq[MessageRecord]] =
    this.lastMessages(take, from, ChatInfo(event))

  /** Focus 等多会话：按 ChatInfo 直接取近期记录 */
  @throws[ExecutionException]
  def lastsForChat(chatInfo: ChatInfo, take: Int, from: Int = 1): Task[Seq[MessageRecord]] =
    this.lastMessages(take, from, chatInfo)

  /**
   * 按 OneBot message_id 取最近一条记录（引用回复展开用）。
   * message_id ≤ 0（自己说的话 / 占位）直接空。
   */
  def findByMessageId(messageId: Long): Task[Option[MessageRecord]] =
    if (messageId <= 0L) ZIO.succeed(None)
    else {
      val one = SqlLiteral("1")
      transactor
        .connect {
          sql"""
            SELECT * FROM message_records
            WHERE message_id = $messageId
            ORDER BY id DESC
            LIMIT $one
          """.query[MessageRecord]
        }
        .map(_.headOption)
    }

  /**
   * 群聊在时间窗内、且 message_id 落在话题卡区间的消息条数（本日热度用）。
   * 忽略 message_id ≤ 0 的占位行。
   */
  def countGroupInWindow(
    groupId: Long,
    since: LocalDateTime,
    until: LocalDateTime,
    minMessageId: Long,
    maxMessageId: Long,
  ): Task[Int] = {
    val lo = math.min(minMessageId, maxMessageId)
    val hi = math.max(minMessageId, maxMessageId)
    if (hi <= 0L || groupId <= 0L) ZIO.succeed(0)
    else {
      val groupType = MessageType.GROUP
      transactor
        .connect {
          sql"""
            SELECT COUNT(*) FROM message_records
            WHERE message_type = $groupType
              AND group_id = $groupId
              AND message_id > 0
              AND message_id >= $lo
              AND message_id <= $hi
              AND timestamp >= $since
              AND timestamp <= $until
          """.query[Long]
        }
        .map(_.headOption.map(_.toInt).getOrElse(0))
    }
  }

  /**
   * 群聊在时间窗内的消息（推梦选题对照原文用）。
   * 忽略 message_id ≤ 0 的占位行。
   */
  def listGroupInWindow(
    groupId: Long,
    since: LocalDateTime,
    until: LocalDateTime,
  ): Task[Seq[MessageRecord]] =
    if (groupId <= 0L) ZIO.succeed(Nil)
    else {
      val groupType = MessageType.GROUP
      transactor
        .connect {
          sql"""
            SELECT * FROM message_records
            WHERE message_type = $groupType
              AND group_id = $groupId
              AND message_id > 0
              AND timestamp >= $since
              AND timestamp <= $until
            ORDER BY message_id ASC, id ASC
          """.query[MessageRecord]
        }
        .map(_.toSeq)
    }

  /**
   * 群聊在 `since` 之后（含）发过真人消息的发送者 QQ 集合。
   * 排除占位行（post_type = placeholder / message_id <= 0）与机器人自身发言（sender_id = self_id）。
   */
  def recentGroupHumanSpeakers(groupId: Long, since: LocalDateTime): Task[Set[Long]] =
    if (groupId <= 0L) ZIO.succeed(Set.empty)
    else {
      val groupType = MessageType.GROUP
      val msgPost = "message"
      transactor
        .connect {
          sql"""
            SELECT DISTINCT sender_id FROM message_records
            WHERE message_type = $groupType
              AND group_id = $groupId
              AND post_type = $msgPost
              AND message_id > 0
              AND sender_id > 0
              AND sender_id <> self_id
              AND timestamp >= $since
          """.query[Long]
        }
        .map(_.toSet)
    }

  /**
   * 取某人在本会话里最近一次非空群名片/昵称（`@` 展开用人名时用）。
   */
  def findLatestSenderName(chatInfo: ChatInfo, senderId: Long): Task[Option[String]] = {
    if (senderId <= 0L) ZIO.succeed(None)
    else {
      val ChatInfo(chatType, chatId) = chatInfo
      val one = SqlLiteral("1")
      val empty = ""
      transactor
        .connect {
          if (MessageType.PRIVATE == chatType) {
            sql"""
              SELECT sender_name FROM message_records
              WHERE message_type = $chatType AND sender_id = $senderId
                AND sender_name <> $empty
              ORDER BY id DESC
              LIMIT $one
            """.query[String]
          } else {
            sql"""
              SELECT sender_name FROM message_records
              WHERE message_type = $chatType AND group_id = $chatId AND sender_id = $senderId
                AND sender_name <> $empty
              ORDER BY id DESC
              LIMIT $one
            """.query[String]
          }
        }
        .map(_.headOption.map(_.trim).filter(_.nonEmpty))
    }
  }

  @throws[ExecutionException]
  private def lastMessages(take: Int, from: Int, chatInfo: ChatInfo): Task[Seq[MessageRecord]] = {
    if (from < 1) ZIO.fail(ExecutionException("倒数条数必须大于或等于1"))
    else if (take <= 0) ZIO.fail(ExecutionException("获取消息数量必须大于或等于零"))
    else {
      val ChatInfo(chatType, chatId) = chatInfo
      val offset = from - 1
      // 分页数字已在上面校验为非负 Int；H2/部分驱动不接受 OFFSET/LIMIT 绑定参数
      val limitLit = SqlLiteral(take.toString)
      val offsetLit = SqlLiteral(offset.toString)
      transactor.connect {
        if (MessageType.PRIVATE == chatType) {
          sql"""
            SELECT * FROM message_records
            WHERE message_type = $chatType AND sender_id = $chatId
            ORDER BY id DESC
            LIMIT $limitLit OFFSET $offsetLit
          """.query[MessageRecord]
        } else {
          sql"""
            SELECT * FROM message_records
            WHERE message_type = $chatType AND group_id = $chatId
            ORDER BY id DESC
            LIMIT $limitLit OFFSET $offsetLit
          """.query[MessageRecord]
        }
      }.map(_.toSeq)
    }
  }

  def isRepeat(implicit context: CommandExecuteContext): Task[Boolean] =
    this.isRepeat(context.eventMessage)

  def isPictureRepeat(implicit context: CommandExecuteContext): Task[Boolean] =
    this.isPictureRepeat(context.eventMessage)

  def isRepeat(event: ChatMessage): Task[Boolean] =
    this.lasts(event, 2, 1).map { it =>
      it.sizeIs == 2 && it.head.message == it.last.message
    }

  def isPictureRepeat(event: ChatMessage): Task[Boolean] =
    this.lasts(event, 2, 1).map { it =>
      it.sizeIs == 2 && QQImg.isPicSame(it.head.message, it.last.message)
    }

  /**
   * 清理超过 N 天的消息记录
   *
   * @param days 天数
   * @return 删除的消息数量
   */
  def cleanUpMessage(days: Int): Task[Int] =
    transactor.connect {
      // days 来自配置整数；沿用原 PostgreSQL 语义（date_trunc + interval）
      sql"""
        DELETE FROM message_records
        WHERE timestamp <= date_trunc('day', (current_timestamp - ($days * INTERVAL '1 day')))
      """.update
    }

  private def displayNameOf(msg: ChatMessage): String =
    Option(msg.sender).map(_.displayName).map(_.trim).getOrElse("")

  private def recordPrivateMessage(msg: PrivateMessage): Task[Int] = {
    val sub = msg.subType.getOrElse(MessageType.SUB_TYPE_NORMAL)
    val name = displayNameOf(msg)
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, font, sender_name)
        VALUES
          (${msg.message}, ${msg.messageId}, ${msg.messageType}, $sub, ${msg.postType},
           ${msg.rawMessage}, ${msg.selfId}, ${msg.senderId}, ${msg.font}, $name)
      """.update
    }
  }

  private def recordGroupMessage(msg: ChatMessage, groupId: Long): Task[Int] = {
    val name = displayNameOf(msg)
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, group_id, font, sender_name)
        VALUES
          (${msg.message}, ${msg.messageId}, ${msg.messageType}, ${MessageType.SUB_TYPE_NORMAL}, ${msg.postType},
           ${msg.rawMessage}, ${msg.selfId}, ${msg.senderId}, $groupId, ${msg.font}, $name)
      """.update
    }
  }

  private def recordPrivateBotSaid(msg: PrivateMessage, line: String, messageId: Long): Task[Int] = {
    val sub = msg.subType.getOrElse(MessageType.SUB_TYPE_NORMAL)
    val emptyName = ""
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, font, sender_name)
        VALUES
          ($line, $messageId, ${msg.messageType}, $sub, ${"message"},
           $line, ${msg.selfId}, ${msg.selfId}, ${msg.font}, $emptyName)
      """.update
    }
  }

  private def recordGroupBotSaid(msg: ChatMessage, groupId: Long, line: String, messageId: Long): Task[Int] = {
    val emptyName = ""
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, group_id, font, sender_name)
        VALUES
          ($line, $messageId, ${msg.messageType}, ${MessageType.SUB_TYPE_NORMAL}, ${"message"},
           $line, ${msg.selfId}, ${msg.selfId}, $groupId, ${msg.font}, $emptyName)
      """.update
    }
  }

  private def recordPrivatePlaceholder(msg: PrivateMessage, content: String): Task[Int] = {
    val placeholderMessage = s"$content ${UUID.randomUUID().toString}"
    val sub = msg.subType.getOrElse(MessageType.SUB_TYPE_NORMAL)
    val emptyName = ""
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, font, sender_name)
        VALUES
          ($placeholderMessage, ${-1L}, ${msg.messageType}, $sub, ${"placeholder"},
           $placeholderMessage, ${msg.selfId}, ${msg.selfId}, ${msg.font}, $emptyName)
      """.update
    }
  }

  private def recordGroupPlaceholder(msg: ChatMessage, groupId: Long, content: String): Task[Int] = {
    val placeholderMessage = s"$content ${UUID.randomUUID().toString}"
    val emptyName = ""
    transactor.connect {
      sql"""
        INSERT INTO message_records
          (message, message_id, message_type, message_sub_type, post_type,
           raw_message, self_id, sender_id, group_id, font, sender_name)
        VALUES
          ($placeholderMessage, ${-1L}, ${msg.messageType}, ${MessageType.SUB_TYPE_NORMAL}, ${"placeholder"},
           $placeholderMessage, ${msg.selfId}, ${msg.selfId}, $groupId, ${msg.font}, $emptyName)
      """.update
    }
  }
}
