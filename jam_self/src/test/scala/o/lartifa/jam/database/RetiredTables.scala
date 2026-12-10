package o.lartifa.jam.database

/**
 * 迁移里创建过、业务代码已经不再使用的表。
 *
 * 退役一张表时只改这里，并补一条版本号更晚的 `drop table` 迁移。
 * [[MigrationTableCoverageSpec]] 会检查两件事：
 * 建过的表要么仍被代码引用，要么出现在 [[names]]；
 * [[names]] 里的每张表都必须被更晚的迁移删除。
 */
object RetiredTables {

  /** 更早的迁移已经删除。 */
  val alreadyDropped: Set[String] = Set(
    "rss_subscription",
    "story_save_inherit",
    "story_save_file",
    "story_instance",
    "story",
    "source_push_history",
    "source_subscriber",
    "source_observer",
  )

  /**
   * 本次删除迁移（V31）要删的表。
   * 覆盖检查会拿掉 V31 再看一遍：这些表应当仍在、且代码里没有引用。
   */
  val droppedInV31: Set[String] = Set(
    "bwy_group_member",
    "bwy_group_project",
    "bwy_notification",
    "bwy_session_history",
    "bwy_group",
    "bwy_project",
    "person_note_facts",
    "person_note_suppressions",
    "person_notes",
    "chat_event_summaries",
  )

  /** 检查用的完整退役名单。 */
  val names: Set[String] = alreadyDropped ++ droppedInV31
}
