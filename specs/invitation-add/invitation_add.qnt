module invitation_add {
  type Result = Empty | Added | LimitExceeded | AlreadyMember | Cancelled | KeyConflict
  type Owner = Absent | ThisInvitation | OtherInvitation
  type Request = Idle | InFlight(int)
  type Receipt = { payload: int, result: Result }
  type Durable = { receipt: Receipt, owner: Owner, cancelled: bool, additions: int }
  type State = { saved: Durable, pending: Request, full: bool, seen: Set[str],
    initiallyOther: bool, firstDecision: Receipt, response: Receipt }
  var state: State

  pure val empty: Receipt = { payload: 0, result: Empty }
  pure def remember(s: State, event: str): State = { ...s, seen: s.seen.union(Set(event)) }
  pure def decide(s: State): Result =
    if (s.saved.cancelled) Cancelled
    else if (s.full) LimitExceeded
    else if (s.saved.owner == OtherInvitation) AlreadyMember
    else Added

  pure def commit(s: State, payload: int): State = {
    val result = decide(s)
    val saved = { ...s.saved, receipt: { payload: payload, result: result } }
    remember({ ...s, firstDecision: saved.receipt, saved: if (result == Added)
      { ...saved, owner: ThisInvitation, additions: saved.additions + 1 }
      else saved }, if (result == Added) "added" else if (result == Cancelled) "cancelled" else "rejected")
  }

  pure def reply(s: State, payload: int): State = {
    val receipt = s.saved.receipt
    val result = if (payload == receipt.payload) receipt.result else KeyConflict
    remember({ ...s, pending: Idle, response: { payload: payload, result: result } },
      if (result == KeyConflict) "collision" else if (result == Added) "successReply" else "rejectionReply")
  }

  pure def compensate(s: State): State = {
    val saved = { ...s.saved, cancelled: true,
      owner: if (s.saved.owner == ThisInvitation) Absent else s.saved.owner }
    remember({ ...s, saved: saved }, "compensated")
  }

  action start(owner: Owner, full: bool): bool =
    state' = { saved: { receipt: empty, owner: owner, cancelled: false, additions: 0 },
      pending: Idle, full: full, seen: Set(),
      initiallyOther: owner == OtherInvitation, firstDecision: empty, response: empty }

  action init = {
    nondet owner = Set(Absent, OtherInvitation).oneOf()
    nondet full = Set(true, false).oneOf()
    start(owner, full)
  }

  action receive(payload: int): bool = all {
    state.pending == Idle,
    state' = remember({ ...state, pending: InFlight(payload), response: empty }, "received"),
  }
  action saveWithOwnership(payload: int, persistOwner: bool): bool = all {
    state.pending == InFlight(payload),
    state.saved.receipt.result == Empty,
    state' = {
      val committed = commit(state, payload)
      if (persistOwner) committed
      else { ...committed, saved: { ...committed.saved, owner: state.saved.owner } }
    },
  }
  action save(payload: int): bool = saveWithOwnership(payload, true)
  action respond(payload: int): bool = all {
    state.pending == InFlight(payload),
    state.saved.receipt.result != Empty,
    state' = reply(state, payload),
  }
  action crash = all {
    state.pending != Idle,
    state' = remember({ ...state, pending: Idle },
      if (state.saved.receipt.result == Empty) "beforeCommit" else "afterCommit"),
  }
  action changeCapacity =
    state' = remember({ ...state, full: not(state.full) }, "changedCapacity")
  action remove = all {
    state.pending == Idle,
    state' = compensate(state),
  }
  action stepWithOwnership(persistOwner: bool): bool = {
    nondet payload = Set(1, 2).oneOf()
    any { receive(payload), saveWithOwnership(payload, persistOwner), respond(payload), crash, changeCapacity, remove }
  }
  action step = stepWithOwnership(true)
  action stepWithoutOwnership = stepWithOwnership(false)

  val atomicCommit = state.saved.receipt == state.firstDecision and
    state.saved.additions == (if (state.saved.receipt.result == Added) 1 else 0)
  val successfulAddOwnsMember = (state.saved.receipt.result == Added and not(state.saved.cancelled))
    implies state.saved.owner == ThisInvitation
  val firstResult = (state.response.result != Empty and
    state.response.payload == state.firstDecision.payload) implies state.response.result == state.firstDecision.result
  val collisionChecked = (state.response.result != Empty and
    state.response.payload != state.firstDecision.payload) implies state.response.result == KeyConflict
  val compensationSafe = state.saved.cancelled implies state.saved.owner != ThisInvitation
  val preservesOther = state.initiallyOther implies state.saved.owner == OtherInvitation

  val wReceived = state.seen.contains("received")
  val wAdded = state.seen.contains("added")
  val wRejected = state.seen.contains("rejected")
  val wCancelled = state.seen.contains("cancelled")
  val wBefore = state.seen.contains("beforeCommit")
  val wAfter = state.seen.contains("afterCommit")
  val wSuccessReply = state.seen.contains("successReply")
  val wRejectionReply = state.seen.contains("rejectionReply")
  val wCollision = state.seen.contains("collision")
  val wCapacity = state.seen.contains("changedCapacity")
  val wRemove = state.seen.contains("compensated")
}
