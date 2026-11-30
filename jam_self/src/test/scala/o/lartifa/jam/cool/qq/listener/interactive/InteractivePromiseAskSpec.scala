package o.lartifa.jam.cool.qq.listener.interactive

import org.apache.pekko.actor.{Actor, ActorRef, ActorSystem, Props}
import o.lartifa.jam.cool.qq.listener.interactive.InteractiveSessionProtocol.Manage
import o.lartifa.jam.model.SpecificSender
import o.lartifa.jam.onebot.domain.ChatMessage
import org.junit.runner.RunWith
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import scala.concurrent.duration.*
import scala.concurrent.{Await, Promise}

/**
 * #43：Interactive Register/Search 用 Promise 回执，不再经 ExtraActor。
 */
@RunWith(classOf[JUnitRunner])
class InteractivePromiseAskSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {
  private val system = ActorSystem("interactive-promise-ask-spec")
  private val noopFn: InteractiveFunction = new InteractiveFunction {
    def apply(session: InteractiveSession, event: ChatMessage): Unit = ()
  }

  /** 镜像 Manager 的 Promise 回执面（不依赖 JamContext.loggerFactory） */
  private class PromiseManager extends Actor {
    private var sessions = Map.empty[SpecificSender, ActorRef]

    override def receive: Receive = {
      case Manage.Register(msgSender, _, reply) =>
        val ref = context.actorOf(Props(new Actor {
          override def receive: Receive = { case _ => () }
        }))
        sessions = sessions.updated(msgSender, ref)
        reply.success(ref)
      case Manage.Search(msgSender, reply) =>
        reply.success(sessions.get(msgSender))
    }
  }

  override def afterAll(): Unit = {
    system.terminate()
  }

  "Manage.Register" should "complete Promise with session ref without ExtraActor" in {
    val manager = system.actorOf(Props(new PromiseManager))
    val sender = SpecificSender.privateOf(10001L)
    val promise = Promise[ActorRef]()
    manager ! Manage.Register(sender, noopFn, promise)
    val ref = Await.result(promise.future, 2.seconds)
    ref.path.elements.last should not be empty
  }

  "Manage.Search" should "complete Promise with Some when registered" in {
    val manager = system.actorOf(Props(new PromiseManager))
    val sender = SpecificSender.privateOf(10002L)
    val register = Promise[ActorRef]()
    manager ! Manage.Register(sender, noopFn, register)
    val session = Await.result(register.future, 2.seconds)

    val search = Promise[Option[ActorRef]]()
    manager ! Manage.Search(sender, search)
    Await.result(search.future, 2.seconds) shouldBe Some(session)
  }

  it should "complete Promise with None when missing" in {
    val manager = system.actorOf(Props(new PromiseManager))
    val search = Promise[Option[ActorRef]]()
    manager ! Manage.Search(SpecificSender.privateOf(10003L), search)
    Await.result(search.future, 2.seconds) shouldBe None
  }
}
