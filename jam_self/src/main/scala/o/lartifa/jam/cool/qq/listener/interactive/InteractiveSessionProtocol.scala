package o.lartifa.jam.cool.qq.listener.interactive

import org.apache.pekko.actor.ActorRef
import o.lartifa.jam.model.SpecificSender

import scala.concurrent.Promise

/**
 * 交互式会话协议
 *
 * Author: sinar
 * 2021/8/18 23:23
 */
object InteractiveSessionProtocol {

  object Manage {
    sealed trait Request

    /** 注册：用 Promise 回执，不再经 ExtraActor 邮箱 */
    case class Register(
      msgSender: SpecificSender,
      f: InteractiveFunction,
      reply: Promise[ActorRef],
    ) extends Request

    /** 注销：会话 Actor 自身就是回执邮箱，仍用 ActorRef */
    case class Unregister(msgSender: SpecificSender, senderRef: ActorRef) extends Request

    /** 查找：用 Promise 回执 */
    case class Search(
      msgSender: SpecificSender,
      reply: Promise[Option[ActorRef]],
    ) extends Request

    sealed trait Response
    case class Unregistered(refOpt: Option[ActorRef]) extends Response
  }

}
