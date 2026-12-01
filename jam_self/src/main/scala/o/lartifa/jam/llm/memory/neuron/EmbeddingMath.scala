package o.lartifa.jam.llm.memory.neuron

/** 纯函数向量工具（单测用固定数组）。 */
object EmbeddingMath {

  def cosine(a: Array[Float], b: Array[Float]): Double = {
    if (a == null || b == null || a.isEmpty || b.isEmpty) return 0.0
    val n = math.min(a.length, b.length)
    var dot = 0.0
    var na = 0.0
    var nb = 0.0
    var i = 0
    while (i < n) {
      val x = a(i).toDouble
      val y = b(i).toDouble
      dot += x * y
      na += x * x
      nb += y * y
      i += 1
    }
    if (na <= 0 || nb <= 0) 0.0
    else dot / (math.sqrt(na) * math.sqrt(nb))
  }

  def bestMatch(
    query: Array[Float],
    neurons: Iterable[Neuron],
  ): Option[(Neuron, Double)] =
    neurons.iterator
      .map(n => n -> cosine(query, n.topicEmbedding))
      .maxByOption(_._2)
}
