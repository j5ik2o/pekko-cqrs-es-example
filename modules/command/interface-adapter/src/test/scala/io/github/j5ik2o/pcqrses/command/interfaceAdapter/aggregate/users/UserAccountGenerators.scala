package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress,
  FirstName,
  LastName,
  UserAccountId,
  UserAccountName
}
import org.scalacheck.Gen

/**
 * #15 の性質テストの生成器。`suchThat`・`whenever` は使わず、構成だけで値を作る（除外を付けない）。
 *
 *   - ID：Crockford Base32 の 26 文字。先頭は ULID の範囲（0〜7）。「違う ID」は同じ ID の末尾の1文字を替えて作る。
 *   - 名・姓：0〜256（`String.length`、サロゲートペアは2と数える）。ASCII・かな・漢字・結合文字（基底＋結合記号）・ サロゲートペア（絵文字）を混ぜ、上限 256
 *     ちょうどを多めに出す。ペアは割らない（正しい UTF-16 だけを作る）。
 *   - メールアドレス：`EmailAddress` の正規表現に合う ASCII の 6〜100 文字。上限 100 ちょうどを多めに出す。
 */
object UserAccountGenerators {

  private val Crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

  val userAccountId: Gen[UserAccountId] =
    for {
      head <- Gen.oneOf("01234567")
      tail <- Gen.listOfN(25, Gen.oneOf(Crockford))
    } yield UserAccountId.from((head +: tail).mkString)

  /** `id` と末尾の1文字だけが違う ID */
  def otherIdOf(id: UserAccountId): UserAccountId = {
    val s = id.asString
    val last = Crockford((Crockford.indexOf(s.last) + 1) % Crockford.length)
    UserAccountId.from(s.init + last)
  }

  /** UTF-16 で1〜2単位の、割ってはいけない1かたまり */
  private val piece: Gen[String] = Gen.frequency(
    4 -> Gen.alphaNumChar.map(_.toString),
    3 -> Gen.choose('ぁ', 'ゖ').map(_.toString), // ひらがな
    3 -> Gen.choose('一', '鿿').map(_.toString), // CJK 統合漢字
    2 -> (for {
      base <- Gen.alphaChar
      mark <- Gen.choose('̀', 'ͯ') // 結合記号
    } yield s"$base$mark"),
    2 -> Gen
      .oneOf(Gen.choose(0x1f600, 0x1f64f), Gen.choose(0x20000, 0x2a6df)) // 絵文字、CJK 拡張 B
      .map(cp => new String(Character.toChars(cp)))
  )

  /** UTF-16 でちょうど `length` 単位の文字列 */
  def unicodeStringOfLength(length: Int): Gen[String] =
    Gen.listOfN(length, piece).map { pieces =>
      val sb = new StringBuilder
      pieces.iterator.takeWhile(_ => sb.length < length).foreach { p =>
        if (sb.length + p.length <= length) sb.append(p)
      }
      while (sb.length < length) sb.append('a')
      sb.toString
    }

  val nameLength: Gen[Int] = Gen.frequency(
    3 -> Gen.const(256),
    1 -> Gen.const(255),
    1 -> Gen.const(0),
    5 -> Gen.choose(1, 256)
  )

  val userAccountName: Gen[UserAccountName] =
    for {
      first <- nameLength.flatMap(unicodeStringOfLength)
      last <- nameLength.flatMap(unicodeStringOfLength)
    } yield UserAccountName(FirstName(first), LastName(last))

  private val localChars = ('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ "._%+-"
  private val domainChars = ('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ ".-"
  private val tldChars = ('a' to 'z') ++ ('A' to 'Z')

  val emailLength: Gen[Int] = Gen.frequency(3 -> Gen.const(100), 5 -> Gen.choose(6, 100))

  /** 長さ `length`（6〜100）のメールアドレス：local@domain.tld */
  def emailAddressOfLength(length: Int): Gen[EmailAddress] =
    for {
      tld <- Gen.choose(2, math.min(6, length - 4)) // local と domain に1文字ずつ残す
      rest = length - tld - 2 // '@' と '.'
      localLength <- Gen.choose(1, rest - 1)
      local <- Gen.listOfN(localLength, Gen.oneOf(localChars))
      domain <- Gen.listOfN(rest - localLength, Gen.oneOf(domainChars))
      tldValue <- Gen.listOfN(tld, Gen.oneOf(tldChars))
    } yield EmailAddress(s"${local.mkString}@${domain.mkString}.${tldValue.mkString}")

  val emailAddress: Gen[EmailAddress] = emailLength.flatMap(emailAddressOfLength)
}
