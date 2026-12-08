package o.lartifa.jam.llm

import org.json4s.JsonDSL.*
import org.json4s.jackson.JsonMethods.{compact, parse, render}
import org.json4s.{JArray, JDecimal, JDouble, JInt, JLong, JValue}
import zio.{Task, ZIO}

/**
 * OpenAI 兼容 Embeddings 客户端（写入 pgvector 前的向量源）。
 */
class OpenAiEmbeddingClient(cfg: () => LLMChatConfig = () => LLMChatConfig.config) {

  def embed(text: String): Task[Array[Float]] = ZIO.attemptBlocking {
    val c = cfg()
    val embKey = c.resolvedEmbeddingApiKey
    val embBase = c.resolvedEmbeddingBaseUrl
    if (embKey.isBlank)
      throw new IllegalStateException("llm_chat.embedding.api_key / chat.api_key 未配置")
    if (c.embeddingModel.isBlank) throw new IllegalStateException("llm_chat.embedding.model 未配置")
    val input = Option(text).getOrElse("").take(8000)
    if (input.isBlank) throw new IllegalArgumentException("embedding 输入为空")
    val payload: JValue =
      ("model" -> c.embeddingModel) ~
        ("input" -> input)
    val body = compact(render(payload))
    val resp = requests.post(
      s"$embBase/embeddings",
      data = body,
      headers = Map(
        "Content-Type" -> "application/json",
        "Authorization" -> s"Bearer $embKey",
      ),
      readTimeout = c.timeoutMs,
      connectTimeout = math.min(c.timeoutMs, 10000),
      check = false,
    )
    if (resp.statusCode < 200 || resp.statusCode >= 300) {
      throw new IllegalStateException(s"Embedding HTTP ${resp.statusCode}: ${resp.text().take(300)}")
    }
    extractEmbedding(resp.text())
  }

  def extractEmbedding(rawJson: String): Array[Float] =
    parse(rawJson) \ "data" match {
      case JArray(items) if items.nonEmpty =>
        items.head \ "embedding" match {
          case JArray(nums) if nums.nonEmpty =>
            nums.iterator.map(toFloat).toArray
          case other =>
            throw new IllegalStateException(s"Embedding 响应缺少 embedding 数组: $other")
        }
      case other =>
        throw new IllegalStateException(s"Embedding 响应缺少 data: $other / ${rawJson.take(300)}")
    }

  private def toFloat(v: JValue): Float =
    v match {
      case JDouble(d) => d.toFloat
      case JDecimal(d) => d.toFloat
      case JInt(i) => i.toFloat
      case JLong(l) => l.toFloat
      case other => throw new IllegalStateException(s"Embedding 元素不是数字: $other")
    }
}

object OpenAiEmbeddingClient {
  val shared: OpenAiEmbeddingClient = new OpenAiEmbeddingClient()
}
