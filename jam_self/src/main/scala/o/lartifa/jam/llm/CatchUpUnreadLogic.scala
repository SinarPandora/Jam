package o.lartifa.jam.llm

/**
 * 离开后补看：满 15 分钟才检；近窗临时 60；候选最多 4 条话头；一轮最多 1 深追 + 2 短接。
 */
object CatchUpUnreadLogic {

  val AwayMinMs: Long = 15L * 60L * 1000L
  val ContextSize: Int = 60
  val FetchLimit: Int = math.min(200, ContextSize * 3 + 8)
  val MaxCandidateLines: Int = 4
  val MaxDeepLines: Int = 1
  val MaxLightLines: Int = 2
  val GroupStaggerMs: Long = 2000L

  def longEnough(awayMs: Long): Boolean =
    awayMs >= AwayMinMs

  /** 普通格才算回到看群。叫醒窗里已经在看，但不在这时补看。 */
  def periodLooking(
    mode: o.lartifa.jam.llm.gate.ActivityCalendarLogic.CalendarMode,
    nowMs: Long,
  ): Boolean =
    o.lartifa.jam.llm.gate.BusyHoursGate.isChatActive(mode, awake = false, nowMs)

  def takeCandidates(
    lines: List[TopicLineGrouper.CandidateLine],
  ): List[TopicLineGrouper.CandidateLine] =
    if (lines.sizeIs <= MaxCandidateLines) lines
    else lines.takeRight(MaxCandidateLines)
}
