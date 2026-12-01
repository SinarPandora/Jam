package o.lartifa.jam.llm.memory.neuron

import java.util.UUID

sealed trait NeuronZone
object NeuronZone {
  case object Active extends NeuronZone
  case object Temporary extends NeuronZone
}

final case class Neuron(
  id: String,
  topicEmbedding: Array[Float],
  topicLabel: String,
  snippets: Vector[String],
  zone: NeuronZone,
  timeCounter: Int,
  activationCounter: Int,
  lastActiveAtMs: Long,
) {
  def appendSnippet(line: String, maxSnippets: Int = 12): Neuron = {
    val t = line.trim
    if (t.isEmpty) this
    else copy(snippets = (snippets :+ t.take(240)).takeRight(maxSnippets))
  }
}

object Neuron {
  def fresh(
    embedding: Array[Float],
    label: String,
    snippets: Vector[String],
    nowMs: Long,
  ): Neuron =
    Neuron(
      id = UUID.randomUUID().toString,
      topicEmbedding = embedding,
      topicLabel = label.take(40),
      snippets = snippets,
      zone = NeuronZone.Active,
      timeCounter = 0,
      activationCounter = 0,
      lastActiveAtMs = nowMs,
    )
}

final case class ChatNeuronState(neurons: Vector[Neuron] = Vector.empty)

final case class NeuronMemorySettings(
  contextSize: Int = 8,
  newTopicMinScore: Double = 0.35,
  activeTimeLimit: Int = 60,
  activationKeep: Int = 10,
  tempGcLimit: Int = 120,
  wallIdleMs: Long = 1_800_000L,
  recallTopK: Int = 20,
  maxActive: Int = 8,
  maxSnippets: Int = 12,
)
