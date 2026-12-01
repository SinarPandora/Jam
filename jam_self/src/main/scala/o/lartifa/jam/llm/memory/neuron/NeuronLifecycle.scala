package o.lartifa.jam.llm.memory.neuron

/**
 * 纯状态转移：消息 tick、墙钟降温、Active 保留/降级、Temp GC 判定。
 */
object NeuronLifecycle {

  /** 全体 +1；墙钟空闲则额外推高 time（逼近降级/GC）。 */
  def tick(
    state: ChatNeuronState,
    nowMs: Long,
    settings: NeuronMemorySettings,
  ): ChatNeuronState = {
    val wall = math.max(0L, settings.wallIdleMs)
    val updated = state.neurons.map { n =>
      var t = n.timeCounter + 1
      if (wall > 0 && nowMs - n.lastActiveAtMs >= wall) {
        t = math.max(t, settings.activeTimeLimit.max(settings.tempGcLimit))
      }
      n.copy(timeCounter = t)
    }
    state.copy(neurons = updated)
  }

  def activate(
    state: ChatNeuronState,
    neuronId: String,
    snippet: String,
    nowMs: Long,
    settings: NeuronMemorySettings,
  ): ChatNeuronState = {
    val next = state.neurons.map { n =>
      if (n.id != neuronId) n
      else
        n.copy(
          zone = NeuronZone.Active,
          activationCounter = n.activationCounter + 1,
          timeCounter = 0,
          lastActiveAtMs = nowMs,
        ).appendSnippet(snippet, settings.maxSnippets)
    }
    state.copy(neurons = next)
  }

  def addActive(
    state: ChatNeuronState,
    neuron: Neuron,
    settings: NeuronMemorySettings,
  ): ChatNeuronState = {
    var neurons = state.neurons :+ neuron
    val active = neurons.filter(_.zone == NeuronZone.Active)
    if (active.sizeIs > settings.maxActive) {
      // 挤掉最久未激活的 Active → Temp
      val victim = active.minBy(_.lastActiveAtMs)
      neurons = neurons.map { n =>
        if (n.id == victim.id) n.copy(zone = NeuronZone.Temporary, timeCounter = 0, activationCounter = 0)
        else n
      }
    }
    state.copy(neurons = neurons)
  }

  /**
   * Active：time 到限且激活不够 → Temp；够则两计数清零。
   * 返回 (新状态, 需要 GC 归档的 Temp 神经元)。
   */
  def applyAgingAndCollectGc(
    state: ChatNeuronState,
    settings: NeuronMemorySettings,
  ): (ChatNeuronState, Vector[Neuron]) = {
    val gc = Vector.newBuilder[Neuron]
    val next = state.neurons.flatMap { n =>
      n.zone match {
        case NeuronZone.Active =>
          if (n.timeCounter >= settings.activeTimeLimit) {
            if (n.activationCounter >= settings.activationKeep)
              Some(n.copy(timeCounter = 0, activationCounter = 0))
            else
              Some(n.copy(zone = NeuronZone.Temporary, timeCounter = 0, activationCounter = 0))
          } else Some(n)
        case NeuronZone.Temporary =>
          if (n.timeCounter >= settings.tempGcLimit) {
            gc += n
            None
          } else Some(n)
      }
    }
    (state.copy(neurons = next), gc.result())
  }

  def formatActiveForPrompt(state: ChatNeuronState): String = {
    val lines = state.neurons
      .filter(_.zone == NeuronZone.Active)
      .sortBy(-_.lastActiveAtMs)
      .zipWithIndex
      .map { case (n, i) =>
        val body =
          if (n.snippets.isEmpty) "（尚无细节）"
          else n.snippets.takeRight(4).mkString(" / ")
        val title = if (n.topicLabel.nonEmpty) n.topicLabel else s"话题${i + 1}"
        s"${i + 1}. $title：$body"
      }
    lines.mkString("\n")
  }
}
