package o.lartifa.jam.llm.memory.neuron

import zio.{Ref, UIO}

/**
 * 进程内会话神经元表；重启后 Active/Temp 清空，长期靠 chat_event_summaries。
 */
final class NeuronStore(ref: Ref[Map[String, ChatNeuronState]]) {

  def get(chatKey: String): UIO[ChatNeuronState] =
    ref.get.map(_.getOrElse(chatKey, ChatNeuronState()))

  def update(chatKey: String)(f: ChatNeuronState => ChatNeuronState): UIO[ChatNeuronState] =
    modify(chatKey) { s =>
      val n = f(s)
      (n, n)
    }

  def modify[A](chatKey: String)(f: ChatNeuronState => (A, ChatNeuronState)): UIO[A] =
    ref.modify { m =>
      val cur = m.getOrElse(chatKey, ChatNeuronState())
      val (a, next) = f(cur)
      (a, m.updated(chatKey, next))
    }
}

object NeuronStore {
  def make: UIO[NeuronStore] =
    Ref.make(Map.empty[String, ChatNeuronState]).map(new NeuronStore(_))

  lazy val shared: NeuronStore =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make).getOrThrowFiberFailure()
    }
}
