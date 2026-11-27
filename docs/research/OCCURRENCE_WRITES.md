# Single-occurrence edits: source contract and admission

The L9d source study (2026-11-17) defines the contract for the first exception.
The [physical-device trial](#first-detached-occurrence-qualification) covers the
production worker. The [recurrence plan](RECURRENCE_WRITES.md) describes the
concurrency limits.

## Pinned official implementation

WebClients commit `c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672` is the reproducible
baseline below; these files were fetched again at that exact revision. This does
not claim that revision is today's HEAD. Android Calendar remains pinned at
`dbc20fa485ca9a3e02988ec8f430145fc9e0b1af` (`release/2.34.1`). Both repositories
carry GPLv3 licenses: [Web](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/LICENSE)
and [Android](https://github.com/ProtonMail/android-calendar/blob/dbc20fa485ca9a3e02988ec8f430145fc9e0b1af/LICENSE).
Any later port must retain notices and record the exact adaptation in
[adapter provenance](../../proton-auth/PROVENANCE.md).

- [createSingleRecurrence](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/applications/calendar/src/app/containers/calendar/recurrence/createSingleRecurrence.ts)
  keeps the UID, removes RRULE/EXDATE, and sets RECURRENCE-ID to the original slot.
  [toExdate](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/exdate.ts)
  uses the master's DATE/DATE-TIME kind and timezone. A moved child's new DTSTART
  does not replace that original identity; changing its kind does not change the
  RECURRENCE-ID kind. Floating or ambiguous original slots must not be guessed.
- [getCurrentVevent](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/applications/calendar/src/app/containers/calendar/eventActions/recurringHelper.ts)
  constructs the old generated occurrence at its original start/end and removes
  RRULE, EXDATE and RECURRENCE-ID before comparison. Its all-day end correction
  belongs to Web's inclusive local-end representation, not Android's exclusive end.
- The SINGLE branch of [getSaveRecurringEventActions](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/applications/calendar/src/app/containers/calendar/eventActions/getSaveRecurringEventActions.ts)
  creates a new remote event for a generated slot, and updates the child ID for
  an existing detached exception. When the master lacks SEQUENCE, it prepends a
  master UPDATE setting SEQUENCE=0; its comment explicitly says the API otherwise
  complains. Ordered operations are not proof of atomic server commit. Android's
  [HandleSaveUseCase](https://github.com/ProtonMail/android-calendar/blob/dbc20fa485ca9a3e02988ec8f430145fc9e0b1af/app/src/main/java/me/proton/android/calendar/domain/usecase/HandleSaveUseCase.kt)
  also calls `handleOriginalEventNullSequence` before creating a single edit.
- [withVeventSequence](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/applications/calendar/src/app/containers/calendar/eventActions/sequence.ts)
  preserves the old sequence when kind, dates and rule are preserved/subset, and
  otherwise increments it. The generated comparison already has no rule, so a
  title/reminder/color-only child can retain the master's sequence; a moved child
  increments it. An existing child's comparison sequence is at least the master's.
  SEQUENCE is not a modification timestamp or a conditional-write token.
- The CREATE's `IsPersonalSingleEdit` is the inverse of
  [getHasUpdatedInviteData](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/mailIntegration/invite.ts).
  This compares dates, rule and normalized shared text/conference properties;
  reminder/color-only changes differ from title/time changes. The flag is not a
  synonym for a personal calendar. Existing exceptions preserve/update their flag
  through the official UPDATE path.

## Signed, encrypted and personal data

[getSyncMultipleEventsPayload](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/applications/calendar/src/app/containers/calendar/getSyncMultipleEventsPayload.ts)
builds `calendar/v1/{calendarID}/events/sync`, carrying MemberID and indexed
operations. A child CREATE uses `Overwrite: 0`, fresh creation keys and a new
remote event ID. It does not link by the master's remote ID or reuse the master's
SharedEventID. The signed UID and RECURRENCE-ID establish the recurrence link.
No source establishes duplicate-free retries after a lost response.

[getCreationKeys](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/crypto/keys/helpers.ts)
and [createCalendarEvent](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/serialize.ts)
select the calendar public key and address signing key. A new child gets a fresh
shared session key and SharedKeyPacket; an UPDATE reuses that child's keys.
Do not reuse a master's session key just because the UID matches.

The [field partition](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/constants.ts)
puts UID, DTSTAMP, DTSTART/DTEND, RECURRENCE-ID and SEQUENCE in the shared signed
part. Summary/description/location belong to shared encrypted signed content.
Calendar status/transparency and exclusions can be in calendar signed content;
calendar comments require encrypted calendar content and its key packet.
[getVeventParts](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/veventHelper.ts)
retains unclassified properties in the encrypted shared part. Preserve qualified
source parts and refuse unsupported data rather than rebuild only visible fields.

[formatData](https://github.com/ProtonMail/WebClients/blob/c9b5f2995744b6f7c8ff1301ca3d5ac4f7a18672/packages/shared/lib/calendar/formatData.ts)
emits Notifications and Color as personal JSON siblings, outside shared ICS.
Default notifications become null; explicit overrides remain lists. Although
`getVeventParts` exposes a personal signed representation, this sync serializer
does not emit that personal part. Existing default-email preservation still applies.

## Existing Android import and required safeguards

`ProtonICalendar` decodes a detached RECURRENCE-ID into `EventRecurrence.original`;
the original kind is independent of the moved DTSTART kind. Import stages the
master before its exceptions. `NativeIncomingProjection` resolves the scoped
series UID hash to an owned master and atomically asserts its geometry/receipt.
`NativeEventValues` writes ORIGINAL_INSTANCE_TIME and ORIGINAL_ALL_DAY; the
incoming writer sets ORIGINAL_ID and ORIGINAL_SYNC_ID to the native master.
A child has its own hashed remote `_SYNC_ID`; a master uses its scoped series UID
hash, while SYNC_DATA4 retains its distinct hashed remote event identity.

L9c accepts only a complete qualified remote family containing the frozen master,
and its native reader asserts no children by ORIGINAL_ID or ORIGINAL_SYNC_ID.
Those guards must remain effective if an exception appears after capture and
before preparation/claim. Color reprojection must include clean master and child
rows, preserve dirty/foreign rows and canonical colors, and remain bounded and
restartable. Display pagination is not evidence of complete remote membership.

## Initial L9d subset and gates

Retain the existing finite DAILY master rule, rights and timezone restrictions.
The initial profile admitted only the first detached child of a master whose complete remote
and native family had no existing exceptions. Subsequent profiles are described
under [further edits](#further-edits-in-the-same-series). Admit one exact original slot, no
guests, no cancellation, no guessed parent or duplicate slot. Target edits are
title, time (including a moved occurrence),
reminders and Proton-palette color. The master must be unchanged. Initially require
an existing valid master SEQUENCE; the source-required compound initialization
for sequence-less masters stays unsupported until separately qualified. This is
an explicit additional gate, not a reinterpretation of saved profiles.

Use a dedicated versioned native/preparation profile through the existing intent,
attempt and proof stores. Existing capsule v4, fingerprint v2 and profiles 1–3
stay frozen. An uncertain child CREATE/UPDATE is inspect-only and never replayed.
Before activation, prove exact family capture, requalification before claim,
crypto with controlled HTTP, independent readback, native/SQL ACK and interrupted
recovery in E3. Then qualify one authorized live test occurrence. E4 clients remain
grouped separately; source knowledge alone does not enable a worker route.

## Native observation

`captureOwnedOccurrenceEdit` is a separate assertion-only observation on the
existing projection port. `calendeer-native-occurrence` version 1 snapshots an
ordinary imported clean master and its first unstamped dirty child. Parent
identity/revision/geometry, exact original slot, complete native family, reminders,
color-key evidence and absence of participants/extended properties are asserted
in one Provider batch. The candidate owns bounded immutable domain data; Android
row locators stay outside it. No identity is stamped and neither row is cleaned.

Transferred CREATE provenance, additional exceptions, unsupported fields and an
unwitnessed absent child color under a colored master remain held. A dirty child
can outlive display-mode changes and parent reprojection. This native profile
does not prove a signed parent SEQUENCE or complete remote membership. The worker
obtains that evidence independently during authenticated preparation and claim.

## Durable local capture

The explicit `captureLocalOccurrence` entry point extends the existing capture
journal. A locally captured master with authenticated editor evidence uses snapshot
schema 5 to retain that evidence across restart. Schema 4 omits the evidence.
Both use the same remote capsule. Local snapshot schema 4 wraps an unchanged historical flat-content
encoding with the exact bounded master and original slot. The journal commits
that context together with its one-shot reservation before any native stamp.
A scoped unique index reserves the master/UID/slot across local identities.
Existing reservations and payloads receive no inferred occurrence context.

Only a fresh reservation may stamp the child with a `local-occurrence-v1` identity
in the same native assertion batch. The master and DIRTY flags stay unchanged.
After interruption, recovery looks up that exact marker and frozen context;
it never reuses a row hint, restamps a consumed reservation or adopts newer edits.
Caller cancellation is checked before the batch and after its return. A lost
reply can leave a committed marker; recovery inspects it rather than writing again.

This is not request capsule v4 or dispatch fingerprint v2: those historical
contracts remain frozen. The worker carries the original captured intent into
occurrence-specific preparation, submission, readback and acknowledgement.

## Occurrence request identity

An explicit dispatch fingerprint v3 binds the frozen master event ID, revision,
UID, canonical rule and personal content, original DATE or DATE-TIME slot, and
flat child content. It nests the unchanged historical content fingerprints;
versions 1 and 2 keep their byte contracts. Matching v3 requires the complete
retained intent and its capture metadata. Bare-content matching and historical
factories remain closed to occurrences.

Protected CREATE capsule v5 likewise requires that independently retained intent
on inspection. It binds the attempt and capture identities to v3, preserves the
whole source JSON, frozen request, key context and notification defaults, and
accepts exactly one child CREATE envelope. Inspection does not authenticate the
master's signed SEQUENCE, qualify rights or authorize dispatch. Those checks
belong to preparation and pre-claim qualification. Historical capsule readers
still reject v5. Inspecting UNKNOWN work neither changes nor resends it.

The existing dispatch and import tables accept fingerprint v3 through explicit
transactional migrations; prior payloads, evidence and acknowledgement states
are copied unchanged. No occurrence preparation, worker, readback or native/SQL
acknowledgement route is activated by this storage contract.

## Source-preserving cryptographic preparation

The explicit decryptor entry point verifies the captured master's shared
signatures and exact full decoded base, then applies the existing closed series
wire profile and writer/key policy. Its bounded raw patcher preserves admitted
opaque properties, keeps the master's UID, removes RRULE and adds RECURRENCE-ID
using the original slot and master timezone. A moved child or kind transition
does not change that original identity. A signed existing SEQUENCE is mandatory;
unchanged generated geometry keeps it, while changed geometry increments it.

Maintained Proton primitives generate a fresh shared session key for the child,
wrap it to the selected calendar key and sign both shared parts. A qualified
signed calendar status/transparency part is verified, timestamped and signed
again. Existing metadata policy preserves unchanged null inheritance or explicit
notifications; changed reminders retain default emails, and colors require the
Proton palette. IsPersonalSingleEdit compares generated shared content with the
replacement, independently of personal reminder/color changes.
Plain-text titles use the upstream trim behavior. Changed titles containing
HTML/entity-sensitive characters remain unsupported until the browser's
sanitization semantics are qualified; unchanged rich titles can keep personal
reminder/color edits. Their retained source is never sanitized or discarded.

The result is a v5 capsule. This operation has no HTTP, persistence,
claim or sending path. Its caller must still obtain fresh authenticated context,
qualify the complete remote/native family and recheck admission before dispatch.
Independent family readback and native/SQL acknowledgement remain separate gates.

## Submission qualification

An explicit occurrence reservation carries the complete retained intent through
the existing submission store and a context-bound draft. Historical constructors,
preparers, codecs and the original transport-permit constructor keep their strict
refusals. The production port exposes v5 only through the captured-draft operations.

Staging and final claim compare the original durable capture context, stamped
native child and complete native family, projected/current master and absence of
local or deferred master work. Current account, mapping, permission, editable
consent and lease guards remain live across awaits and the independent claim
transaction, including after its process-local right has been consumed.

Authenticated preparation reuses the bounded complete UID-family verifier before
and after crypto. Submission repeats those reads and compares source, key context
and notification defaults, then sends the retained request through an explicit
v5 single-use permit. Its validation view preserves the actual null notifications,
emails and signed calendar part in the original transport bytes. The request is
never replaced by its freshly generated comparison payload. These reads provide
no atomic server lock against a concurrent external edit.

Claim commits UNKNOWN before any transport call. Responses are protected evidence;
both success and lost replies remain UNKNOWN at this stage. Replaying that work
does not prepare, read fresh remote context or send again. Before a payload is
retained, a qualified retry can resume preparation for the original reservation
under a new preparation epoch. A retained unclaimed payload may use the existing
explicit qualified resume policy. Occurrence staging checks editable consent
before reservation and during qualification and retention.

## Independent occurrence readback

The explicit captured inspector can now open an UNKNOWN v5 attempt with its
retained intent. A bounded authenticated UID query must return exactly two
distinct IDs, including the frozen master. The inspector fetches both events,
checks the original master source and signed base, then decrypts and verifies
the child against the retained attempt. Its original slot, generated signed
packets, personal flag, notifications (including null inheritance or email),
color and current decoded content must match. The GET response may supply
authors for the signatures. The inspector checks membership again and returns
the child's observed ID and revision. A protected success response can constrain
that ID. Missing responses still require the full independent proof.

These reads do not provide an atomic server snapshot. Incomplete or conflicting
observations remain UNKNOWN. Inspection has no journal or send capability.
After the initial submission the worker attempts readback in the same pass.
If proof is incomplete, a later pass inspects the retained attempt without resubmitting.

## First detached occurrence qualification

A physical /e/OS Calendar trial created a three-instance timed DAILY master on
the test service. The client edited the middle instance. The scoped submission
verified the child and unchanged master, acknowledged the original Android row,
and completed handoff. A second, inspection-only run reopened the retained result.
This first trial used the scoped port.

A second physical /e/OS Calendar trial exercised automatic sync on a fresh
three-instance timed DAILY series. The client renamed only the middle instance.
With the Calendeer activity closed and without a manual sync, the original
Android child row was acknowledged. A subsequent read-only inspection found
completed worker state, a released handoff and exactly the signed child and
unchanged master on Proton. Other client, field and recurrence combinations
were outside this trial.

The production worker uses the account-serialized v5 port. The debug-only probe
restricts the same port to one frozen intent, attempt, calendar generation and
verified account hash.

`CalendarScopedOccurrenceLiveDeviceTest.qualifyOneRetainedClientEdit` requires a
synthetic timed series with a signed, supported source and no remote exception.
Its title must be `Calendeer series <token>`. Edit one generated instance in
the calendar client and give the exception the title `Calendeer exception <token>`.
Select a calendar already enabled for editing. The test does not change settings.

For a dedicated QA calendar, `CalendarOccurrenceFixtureLiveDeviceTest` can
enroll the test calendar, verify its queues, open editable mode temporarily,
create the synthetic master once, and observe its import and the client's child.
Its `CLOSE` phase restores read-only mode if the fixture enabled editing.
With `occurrenceWorkerFixture=true`, save the edit in the calendar client and
wait for native acknowledgement before starting `VERIFY_WORKER`. This phase
checks the completed system work and independently reads the remote family.

The instrumentation arguments are `occurrenceLivePhase` (`CHECK`, `SEND` or `INSPECT`),
`occurrenceFixture` (12 lowercase hex digits), `occurrenceAccountHash` (the
authorized identity hash), `occurrenceCalendarHash`, `occurrenceMasterHash`,
`occurrenceRevisionHash` (SHA-256 of each opaque UTF-8 value), `occurrenceGeneration`,
`occurrenceOriginalUtc` and `occurrenceCaptureUtc` (whole-second ISO instants).
`CHECK` reads the enrolled child row and verifies its native shape before any reservation.
`SEND` uses the same `occurrenceChildRow` for initial capture. The attempt
and capture UUIDs are stable per token. An existing reservation refuses a new
`SEND`. `INSPECT` requires the original UNKNOWN and never prepares or submits.
Keep all run-specific arguments and observations private.

After a verified transfer, compatible remote updates can reach the same child
through a conditional Provider batch. The original slot and both parent links
remain qualified. Unrelated event projections can drain. A clean master can
receive remote changes to its title, description, location, color and reminders.
The Provider verifies the stamped exception and its original slot in the same
transaction that updates the master. A local edit on the child survives that
transaction. Recovery verifies the master's stored projection nonce before
advancing its baseline and qualifying a subsequent child revision.

A change to series geometry or deletion of the master keeps the incoming
projection in `CREATE_PENDING`. Retiring the pair requires separate evidence
for the exception's removal.

## Further edits in the same series

Selecting a different generated date creates a distinct detached child. The
additional-occurrence capsule records each existing child's ID, revision and
original slot. Preparation and claim require the requested slot to be free.
Readback requires one additional signed child and the original master and
siblings. Earlier first-occurrence capsules retain their original membership
checks. In a physical /e/OS trial the third date was renamed after the middle
one had been edited. Independent reads confirmed both original revisions and
the new event on the selected date.

Editing an acknowledged Calendeer exception uses personal UPDATE v4. Its
intent identifies the existing child and freezes its original recurrence slot,
the master and the siblings. The update reuses the child's ID and shared key.
Readback requires the signed new child revision and the frozen family. A lost
response permits inspection only. A pending Android acknowledgement can resume
against the same receipt if the user has kept the submitted content. The Android
projection retains the local organizer so calendar apps can reopen the child
for editing. Incoming sync repairs older clean children in pages of eight
after verifying their calendar, master and creation receipt.

When resuming a prepared UPDATE, the worker opens the original CREATE capsule
before entering the authenticated submission. The callback checks the exact
stored capsule, its binding, current policy, local edit and Provider rows while
the adapter holds its lock. This permits recovery after an app upgrade.

In the physical /e/OS trial the edited middle occurrence had one prepared
UPDATE when the app was upgraded. A normal sync resumed it. Independent
readback confirmed the same child ID at a new revision, its original slot,
and the unchanged master and third-date exception. Android acknowledged the
change on the original Provider row. The third date was then edited again
in /e/OS with Calendeer closed. Automatic sync completed one UPDATE on the
same native row and Proton ID. A separate signed read verified that the
middle date kept its updated revision and the family still had three members.

The series must be personal, finite DAILY, without guests or exclusions, and
each original slot must be unambiguous. A pending sibling or incomplete family
can delay the edit. A remote master geometry change remains outside this
profile. The remote checks are successive reads and do not lock the series.
