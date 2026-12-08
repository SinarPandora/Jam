package o.lartifa.jam.llm

/**
 * 社交记忆仍复用的纯函数（旧人物笔记读写已退役）。
 * 夜间整理 / 反射写印象时，拦掉「把全局主从误挂到发言人」的句子。
 */
object PersonMemoryMerge {

  /**
   * 自动识人不应挂到「当前说话人」名下的全局主从 / Bot 侧身份句。
   * 主人手写印象不在此拦截。
   */
  def isBotGlobalMisattribution(content: String): Boolean = {
    val t = Option(content).map(_.trim).getOrElse("")
    if (t.isEmpty) false
    else {
      val hits =
        t.contains("我的主人") ||
          t.contains("你的主人") ||
          t.contains("称呼我的主人") ||
          t.contains("你的管理") ||
          t.contains("我的管理") ||
          t.contains("是你的主人") ||
          t.contains("是你的管理") ||
          t.contains("机器人的主人")
      hits || (t.contains("主人") && t.contains("管理") && (t.contains("称呼") || t.contains("约定") || t.contains("固定")))
    }
  }
}
