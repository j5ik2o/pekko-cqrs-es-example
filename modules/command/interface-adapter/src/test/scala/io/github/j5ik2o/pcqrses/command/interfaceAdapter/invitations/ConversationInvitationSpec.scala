package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import org.scalacheck.Gen
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.time.Instant

class ConversationInvitationSpec extends AnyWordSpec with ScalaCheckPropertyChecks {
  private def id(n: Int): String = f"$n%026d"
  private val owner = MemberId(id(1))
  private val member = MemberId(id(2))
  private val invite = InvitationId(id(3))
  private val now = Instant.EPOCH

  "A recovered conversation" should {
    "return the first success without another event after the reply is lost" in {
      val created = ConversationRecord.ConversationCreated_V1(owner)
      val (_, record) = ConversationState().applyRecord(created).add(invite, member, now)
      val recovered = List(created, record.get).foldLeft(ConversationState())(_.applyRecord(_))

      assert(recovered.add(invite, member, now.plusSeconds(300)) == (AddResult.Added, None))
    }

    "return a rejection decided before the conversation was created" in {
      val (result, record) = ConversationState().add(invite, member, now)
      assert(result == AddResult.ConversationNotCreated)
      val recovered = (record.toList :+ ConversationRecord.ConversationCreated_V1(owner))
        .foldLeft(ConversationState())(_.applyRecord(_))

      assert(recovered.add(invite, member, now) == (AddResult.ConversationNotCreated, None))
    }

    "keep the first result for generated capacities, existing members, retries and cancellation orders" in {
      val capacities = Gen.frequency(1 -> Gen.const(0), 1 -> Gen.const(100), 4 -> Gen.choose(1, 99))
      forAll(
        capacities,
        Gen.oneOf(true, false),
        Gen.oneOf(true, false),
        Gen.choose(1, 20),
        minSuccessful(200)) { (size, existing, cancelFirst, retries) =>
        val existingMembers =
          (0 until size).map(n => MemberId(id(n + 100)) -> Option.empty[InvitationId]).toMap
        val target = if (existing && size > 0) MemberId(id(100)) else member
        val other = MemberId(id(4))
        val initial = ConversationState(conversation = Some(Conversation(existingMembers)))
        val expected =
          if (cancelFirst) AddResult.Cancelled
          else if (size == 100) AddResult.MemberLimitExceeded
          else if (existing && size > 0) AddResult.AlreadyMember
          else AddResult.Added

        val beforeAdd = if (cancelFirst) initial.remove(invite, target)._2.toList else Nil
        val before = beforeAdd.foldLeft(initial)(_.applyRecord(_))
        val (result, record) = before.add(invite, target, now)
        assert(result == expected)
        assert(record.nonEmpty)

        val afterAdd = before.applyRecord(record.get)
        val expectedMembers =
          if (expected == AddResult.Added) existingMembers.updated(target, Some(invite))
          else existingMembers
        assert(afterAdd.conversation.get.members == expectedMembers)
        assert(afterAdd.remove(invite, other) == (RemoveResult.KeyConflict, None))
        val afterRemoval = afterAdd.remove(invite, target)._2.toList
        val recovered = (beforeAdd ++ record ++ afterRemoval).foldLeft(initial)(_.applyRecord(_))

        for (day <- 1 to retries) {
          val later = now.plusSeconds(day * 86400L)
          assert(recovered.add(invite, target, later) == (expected, None))
          assert(recovered.add(invite, other, later) == (AddResult.KeyConflict, None))
          assert(recovered.remove(invite, target) == (RemoveResult.Removed, None))
        }
        assert(recovered.conversation.get.members == existingMembers)
      }
    }
  }
}
