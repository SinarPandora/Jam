package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.memory.neuron.{EmbeddingMath, NeuronStore, NeuronZone}
import o.lartifa.jam.llm.{LlmChatConfig, OpenAiEmbeddingClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

final class NeuronReplyGate(
  state: SessionGateState = SessionGateState.shared,
  store: NeuronStore = NeuronStore.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends SharedReplyGate(state, () => cfg().neuronGate) {

  override protected def neuronRelevant(event: ChatMessage, chat: ChatInfo): Task[Boolean] = {
    val c = cfg()
    if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank) ZIO.succeed(false)
    else {
      val text = Option(event.message).getOrElse("").take(500)
      if (text.isBlank) ZIO.succeed(false)
      else
        for {
          emb <- embedder.embed(text).catchAll(_ => ZIO.succeed(Array.empty[Float]))
          st <- store.get(chat.serialize)
          hit =
            if (emb.isEmpty) false
            else {
              val active = st.neurons.filter(_.zone == NeuronZone.Active)
              EmbeddingMath.bestMatch(emb, active).exists(_._2 >= c.neuron.newTopicMinScore)
            }
        } yield hit
    }
  }
}

object NeuronReplyGate {
  val shared: NeuronReplyGate = new NeuronReplyGate()
}
