package o.lartifa.jam.llm

/**
 * 把浮点向量编成 pgvector 可接收的字面量：`[0.1,0.2,...]`。
 */
object PgVectorLiteral {

  def fromFloats(values: Array[Float]): String =
    values.iterator.map(v => f"$v%.8f").mkString("[", ",", "]")

  def fromFloats(values: Seq[Float]): String =
    fromFloats(values.toArray)

  /** 解析 OpenAI embeddings.data[0].embedding 的 JSON 数组文本（测试用） */
  def parseJsonArray(raw: String): Array[Float] = {
    val trimmed = raw.trim
    require(trimmed.startsWith("[") && trimmed.endsWith("]"), s"不是向量 JSON：$trimmed.take(80)")
    trimmed
      .substring(1, trimmed.length - 1)
      .split(',')
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(_.toFloat)
      .toArray
  }
}
