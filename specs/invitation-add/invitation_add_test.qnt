module invitation_add_test {
  import invitation_add.* from "./invitation_add"

  run replaysSuccessAfterCrashTest =
    start(Absent, false)
      .then(receive(1)).then(save(1)).then(crash)
      .then(changeCapacity).then(receive(1)).then(respond(1))
      .expect(state.response.result == Added and state.saved.additions == 1 and state.saved.owner == ThisInvitation)

  run replaysRejectionAfterCapacityChangesTest =
    start(Absent, true)
      .then(receive(1)).then(save(1)).then(crash)
      .then(changeCapacity).then(receive(1)).then(respond(1))
      .expect(state.response.result == LimitExceeded and state.saved.owner == Absent)

  run retriesUncommittedRequestTest =
    start(Absent, false)
      .then(receive(1)).then(crash)
      .expect(state.saved.receipt == empty and state.saved.owner == Absent)
      .then(receive(1)).then(save(1)).then(respond(1))
      .expect(state.response.result == Added and state.saved.additions == 1)

  run conflictKeepsOriginalTest =
    start(Absent, false)
      .then(receive(1)).then(save(1)).then(respond(1))
      .then(receive(2)).then(respond(2)).expect(state.response.result == KeyConflict)
      .then(receive(1)).then(respond(1))
      .expect(state.response.result == Added and state.saved.additions == 1)

  run compensationBeforeAddBlocksItTest =
    start(Absent, false).then(remove).then(remove)
      .then(receive(1)).then(save(1)).then(respond(1))
      .expect(state.response.result == Cancelled and state.saved.owner == Absent)

  run compensationAfterAddDoesNotEraseResultTest =
    start(Absent, false)
      .then(receive(1)).then(save(1)).then(crash).then(remove)
      .then(receive(1)).then(respond(1))
      .expect(state.response.result == Added and state.saved.owner == Absent)

  run compensationPreservesExistingMemberTest =
    start(OtherInvitation, false).then(remove).then(remove)
      .expect(state.saved.owner == OtherInvitation)

  run preservesAlreadyMemberAfterConversationFillsTest =
    start(OtherInvitation, false).then(receive(1)).then(save(1)).then(crash)
      .then(changeCapacity).then(receive(1)).then(respond(1))
      .expect(state.response.result == AlreadyMember and state.saved.owner == OtherInvitation)
}
