package o.lartifa.jam.llm

/**
 * 开口预算硬顶执行器：
 * 单次开口最多保留 maxDeep（默认 1）条「深追」+ maxLight（默认 2）条「点一下」，其余强制不回。
 * 全都不回也合法。
 */
object ReplyBudgetEnforcer {

  sealed trait LineAction
  object LineAction {
    case object Skip extends LineAction
    case object Light extends LineAction
    final case class Deep(think: Boolean = false) extends LineAction
  }

  final case class ApprovedLine(
    line: TopicLineGrouper.CandidateLine,
    action: LineAction,
  )

  def enforce(
    lines: List[TopicLineGrouper.CandidateLine],
    judgments: Map[String, LineAction],
    maxDeep: Int = 1,
    maxLight: Int = 2,
  ): List[ApprovedLine] = {
    if (lines.isEmpty) Nil
    else {
      val deepCap = math.max(0, maxDeep)
      val lightCap = math.max(0, maxLight)

      val indexed = lines.zipWithIndex
      val deepPool = indexed.collect {
        case (line, idx) if judgments.get(line.id).exists(_.isInstanceOf[LineAction.Deep]) =>
          val think = judgments(line.id).asInstanceOf[LineAction.Deep].think
          (line, idx, think)
      }

      val sortedDeep = deepPool.sortBy { case (line, idx, _) =>
        (-priorityScore(line), -idx)
      }
      val keptDeep = sortedDeep.take(deepCap)
      val overflowDeepAsLight = sortedDeep.drop(deepCap).map { case (line, idx, _) => (line, idx) }

      val explicitLight = indexed.collect {
        case (line, idx) if judgments.get(line.id).contains(LineAction.Light) => (line, idx)
      }
      val combinedLight = (explicitLight ++ overflowDeepAsLight).sortBy { case (line, idx) =>
        (-priorityScore(line), -idx)
      }
      val keptLight = combinedLight.take(lightCap)

      val approved =
        keptDeep.map { case (line, idx, think) => (idx, ApprovedLine(line, LineAction.Deep(think))) } ++
          keptLight.map { case (line, idx) => (idx, ApprovedLine(line, LineAction.Light)) }

      approved.sortBy(_._1).map(_._2)
    }
  }

  /** 客观特征优先级（不掺说话人偏好）：叫到/引用机器人 > 有提问 > 讨论回合多 > 最新线。 */
  private def priorityScore(line: TopicLineGrouper.CandidateLine): Int =
    (if (line.mentionsOrQuotesBot) 10000 else 0) +
      (if (line.hasQuestion) 1000 else 0) +
      math.min(99, line.turnCount) * 10 +
      (if (line.isLatest) 1 else 0)
}
