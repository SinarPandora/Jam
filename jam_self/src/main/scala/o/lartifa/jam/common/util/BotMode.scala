package o.lartifa.jam.common.util

import o.lartifa.jam.cool.qq.listener.SleepingStateListener
import o.lartifa.jam.onebot.OneBotInbound

/**
 * 清醒 / 睡眠切换（不再碰 EventManager）。
 *
 * Author: sinar
 * 2026/11/28
 */
object BotMode {

  def switchToSleepMode(): Unit =
    OneBotInbound.setMessageHandler(chat => SleepingStateListener.listen(chat))

  def switchToWakeUpMode(): Unit =
    OneBotInbound.resetMessageHandler()
}
