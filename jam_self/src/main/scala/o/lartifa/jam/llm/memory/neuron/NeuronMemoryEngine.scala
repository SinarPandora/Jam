package o.lartifa.jam.llm.memory.neuron

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.llm.{EventMemorySummarize, LlmChatConfig, OpenAiChatClient, OpenAiEmbeddingClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{ChatEventSummaryPool, JamContext}
import zio.{Task, ZIO}

/**
 * 神经元工作记忆：嵌入建/激活话题，混合时钟老化，仅 Active 进 prompt，GC 归档进事件摘要。
 */
final class NeuronMemoryEngine(
  store: NeuronStore = NeuronStore.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  summaries: ChatEventSummaryPool = ChatEventSummaryPool.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
) extends MemoryEngine {

  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[NeuronMemoryEngine])

  def dialogueContextSize: Int = math.max(1, cfg().neuron.contextSize)

  def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] = {
    val settings = cfg().neuron
    val key = chat.serialize
    val t = nowMs()
    for {
      _ <- ensureEmbeddingOrWarn
      state <- store.update(key) { s =>
        val ticked = NeuronLifecycle.tick(s, t, settings)
        val (aged, _) = NeuronLifecycle.applyAgingAndCollectGc(ticked, settings)
        aged
      }
    } yield MemoryPromptBits(eventMemory = NeuronLifecycle.formatActiveForPrompt(state))
  }

  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = {
    val c = cfg()
    val settings = c.neuron
    if (c.embeddingModel.isBlank) {
      ZIO.succeed(logger.debug("neuron 引擎需要 embedding_model，跳过观察"))
    } else if (c.resolvedEmbeddingApiKey.isBlank) ZIO.unit
    else {
      val chat = ChatInfo(event)
      val key = chat.serialize
      val line = formatLine(userText, botReply)
      val t = nowMs()
      for {
        emb <- embedder.embed(userText.take(500)).catchAll { err =>
          ZIO.succeed(logger.debug(s"neuron 嵌入失败：${err.getMessage}")).as(Array.empty[Float])
        }
        _ <-
          if (emb.isEmpty) ZIO.unit
          else
            for {
              recalled <- summaries
                .recentSummaries(chat, settings.recallTopK)
                .catchAll(_ => ZIO.succeed(Nil))
              gc <- store.modify(key) { raw =>
                var s = NeuronLifecycle.tick(raw, t, settings)
                EmbeddingMath.bestMatch(emb, s.neurons) match {
                  case Some((hit, score)) if score >= settings.newTopicMinScore =>
                    s = NeuronLifecycle.activate(s, hit.id, line, t, settings)
                  case _ =>
                    val label = userText.replace('\n', ' ').trim.take(24)
                    val seed = recalled.map(_.take(120)).toVector
                    val neu =
                      Neuron.fresh(emb, label, seed, t).appendSnippet(line, settings.maxSnippets)
                    s = NeuronLifecycle.addActive(s, neu, settings)
                }
                val (aged, doomed) = NeuronLifecycle.applyAgingAndCollectGc(s, settings)
                (doomed, aged)
              }
              _ <- ZIO.foreachDiscard(gc)(archiveNeuron(chat, _))
            } yield ()
      } yield ()
    }
  }

  private def archiveNeuron(chat: ChatInfo, n: Neuron): Task[Unit] = {
    val snippets =
      if (n.snippets.nonEmpty) n.snippets.toList
      else List(Option(n.topicLabel).filter(_.nonEmpty).getOrElse("（空话题）"))
    val prompt = EventMemorySummarize.buildPrompt(snippets, cfg().eventMemoryPrompt)
    chatClient
      .complete(prompt.system, prompt.user, reflect = true)
      .map(EventMemorySummarize.sanitizeSummary(_))
      .flatMap(sum => summaries.insertSummary(chat, sum, cfg().eventRetainMax))
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"neuron GC 归档失败：${err.getMessage}"))
      }
  }

  private def ensureEmbeddingOrWarn: Task[Unit] =
    if (cfg().embeddingModel.isBlank)
      ZIO.succeed(logger.debug("memory.engine=neuron 但未配置 embedding_model，Active 区可能为空"))
    else ZIO.unit

  private def formatLine(userText: String, botReply: String): String = {
    val u = Option(userText).getOrElse("").replace('\n', ' ').trim.take(120)
    val b = Option(botReply).getOrElse("").replace('\n', ' ').trim.take(80)
    if (b.isEmpty) u else s"对方：$u｜你：$b"
  }
}

object NeuronMemoryEngine {
  val shared: NeuronMemoryEngine = new NeuronMemoryEngine()
}
