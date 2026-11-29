package o.lartifa.jam.onebot.protocol.event

import zio.blocks.schema.Schema

/**
 * OneBot v11 通知事件 wire（snake_case；多余字段忽略）。
 *
 * Author: sinar
 * 2026/11/28
 */
final case class WireUploadFile(
  id: Option[String] = None,
  name: Option[String] = None,
  size: Option[Long] = None,
  busid: Option[Long] = None,
) derives Schema

final case class WireNoticeEvent(
  post_type: String,
  notice_type: String,
  self_id: Long,
  time: Long,
  user_id: Long = 0L,
  sub_type: Option[String] = None,
  group_id: Option[Long] = None,
  target_id: Option[Long] = None,
  operator_id: Option[Long] = None,
  sender_id: Option[Long] = None,
  message_id: Option[Long] = None,
  file: Option[WireUploadFile] = None,
  duration: Option[Long] = None,
  card_new: Option[String] = None,
  card_old: Option[String] = None,
  title: Option[String] = None,
  name_new: Option[String] = None,
  operator_nick: Option[String] = None,
  times: Option[Long] = None,
  is_add: Option[Boolean] = None,
  status_text: Option[String] = None,
  content: Option[String] = None,
  peer_id: Option[Long] = None,
  tag: Option[String] = None,
  message: Option[String] = None,
) derives Schema
