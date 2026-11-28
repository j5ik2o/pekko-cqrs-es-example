package org.apache.pekko.persistence.journal.inmem

import com.typesafe.config.Config
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.test.JournalControl
import org.apache.pekko.pattern.after
import org.apache.pekko.persistence.AtomicWrite
import org.apache.pekko.serialization.{SerializationExtension, Serializers}

import scala.collection.immutable
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Try

/**
 * persistence id ごとに、書き込みの完了と復元の始まりを遅らせられる inmem journal（遅らせ方は `JournalControl` で決める）。
 *
 * 書き込みそのものは journal のアクターの中で先に済ませ、完了の通知だけを遅らせる（InmemJournal の状態を scheduler
 * のスレッドから触らないため）。復元は最大のシーケンス番号の読み出し（`asyncReadHighestSequenceNr`、イベントが無い persistence id
 * でも必ず呼ばれる）を遅らせる。
 *
 * イベントは直列化して復元したものを保存する。`test-serialization = on` は直列化で例外が出ないかを見るだけで、
 * 元のオブジェクトを保存するので、復元のときにイベントがバイト列を通らないため。`InmemJournal` は Scala 3 からは pekko の外で継承できないので、 この package
 * に置く。
 */
class ControlledInmemJournal(cfg: Config) extends InmemJournal(cfg) {

  private lazy val serialization = SerializationExtension(context.system)

  private def roundTrip(payload: AnyRef): AnyRef = {
    val serializer = serialization.findSerializerFor(payload)
    val manifest = Serializers.manifestFor(serializer, payload)
    val bytes = serialization.serialize(payload).get
    serialization.deserialize(bytes, serializer.identifier, manifest).get
  }

  override def asyncWriteMessages(
    messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] = {
    val roundTripped = messages.map { w =>
      w.copy(payload = w.payload.map(p => p.withPayload(roundTrip(p.payload.asInstanceOf[AnyRef]))))
    }
    val written = super.asyncWriteMessages(roundTripped)
    messages.foreach(w => JournalControl.recordWritten(w.persistenceId, w.highestSequenceNr))
    val delay = messages.map(w => JournalControl.writeDelay(w.persistenceId)).max
    if (delay == Duration.Zero) written
    else after(delay, context.system.scheduler)(written)(using context.dispatcher)
  }

  override def asyncReadHighestSequenceNr(
    persistenceId: String,
    fromSequenceNr: Long): Future[Long] = {
    val read = super.asyncReadHighestSequenceNr(persistenceId, fromSequenceNr)
    val delay = JournalControl.replayDelay(persistenceId)
    if (delay == Duration.Zero) read
    else after(delay, context.system.scheduler)(read)(using context.dispatcher)
  }
}
