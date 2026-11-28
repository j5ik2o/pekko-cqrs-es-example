package io.github.j5ik2o.pcqrses.command.interfaceAdapter.test

import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*

/** `org.apache.pekko.persistence.journal.inmem.ControlledInmemJournal` の遅れの指定と、書いた最大のシーケンス番号の記録 */
object JournalControl {

  val PluginConfig: String =
    """
       |pekko.persistence.journal {
       |  plugin = "pekko.persistence.journal.inmem"
       |  inmem {
       |    class = "org.apache.pekko.persistence.journal.inmem.ControlledInmemJournal"
       |    plugin-dispatcher = "pekko.actor.default-dispatcher"
       |    test-serialization = on
       |  }
       |}
       |""".stripMargin

  private val writeDelays = new ConcurrentHashMap[String, FiniteDuration]()
  private val replayDelays = new ConcurrentHashMap[String, FiniteDuration]()
  private val highestWritten = new ConcurrentHashMap[String, java.lang.Long]()

  def setWriteDelay(persistenceId: String, delay: FiniteDuration): Unit =
    writeDelays.put(persistenceId, delay)

  def setReplayDelay(persistenceId: String, delay: FiniteDuration): Unit =
    replayDelays.put(persistenceId, delay)

  def writeDelay(persistenceId: String): FiniteDuration =
    writeDelays.getOrDefault(persistenceId, Duration.Zero)

  def replayDelay(persistenceId: String): FiniteDuration =
    replayDelays.getOrDefault(persistenceId, Duration.Zero)

  /** journal に書いた最大のシーケンス番号。書いていなければ 0 */
  def highestWrittenSequenceNr(persistenceId: String): Long =
    highestWritten.getOrDefault(persistenceId, 0L)

  def recordWritten(persistenceId: String, sequenceNr: Long): Unit =
    highestWritten.merge(
      persistenceId,
      sequenceNr,
      (a, b) => java.lang.Long.valueOf(math.max(a.longValue, b.longValue)))
}
